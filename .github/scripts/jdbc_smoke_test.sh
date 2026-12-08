#!/usr/bin/env bash
# Smoke test of a built grok_connect image: boots it, checks the runtime contract
# (user, locale, JVM settings), asks every provider for a connection test and runs real
# queries through the HTTP API.
#   main:     Access (northwind.mdb shipped in the image), SQLite through the JVM directly
#             (not an HTTP provider; proves the native sqlite-jdbc loads on musl)
#             and Postgres (service container on localhost:5432).
#   extended: /conn advertises exactly the quarantined providers.
# Also lists the native libraries bundled in the jars and what the musl loader
# cannot resolve in them (informational).
# Usage: jdbc_smoke_test.sh <image> <main|extended>
set -euo pipefail

image=$1
flavor=$2
name=grok-connect-smoke
url=http://localhost:1234
work=$(mktemp -d)

fail() { echo "SMOKE FAIL: $*" >&2; exit 1; }

cleanup() {
  echo "::group::grok_connect container log"
  docker logs "$name" 2>&1 | tail -n 300 || true
  echo "::endgroup::"
  docker rm -f "$name" > /dev/null 2>&1 || true
}
trap cleanup EXIT

docker run -d --name "$name" --network host "$image" > /dev/null

for _ in $(seq 1 90); do
  if curl -sf "$url/health" > /dev/null 2>&1; then break; fi
  if [ "$(docker inspect -f '{{.State.Running}}' "$name")" != "true" ]; then fail "container exited"; fi
  sleep 2
done
[ "$(curl -sf "$url/health")" = "OK" ] || fail "/health did not answer OK"
echo "health: OK"

ids=$(docker exec "$name" id)
echo "id: $ids"
[[ "$ids" == "uid=1001(grok) gid=2001(grok)"* ]] || fail "unexpected user: $ids"
docker exec "$name" sh -c 'echo "LANG=$LANG LC_ALL=$LC_ALL"; java -version 2>&1'
[ "$(docker exec "$name" sh -c 'echo $LANG/$LC_ALL')" = "C.UTF-8/C.UTF-8" ] || fail "locale is not C.UTF-8"
docker exec "$name" sh -c 'grep -qx "networkaddress.cache.ttl=5" "$JAVA_HOME/lib/security/java.security"' \
  || fail "networkaddress.cache.ttl=5 missing from java.security"
docker exec "$name" cat /home/grok/git-info.txt
docker exec "$name" test -f /home/grok/northwind/Northwind.sl3 || fail "northwind files missing"

curl -sf "$url/conn" > "$work/conn.json"
providers=$(python3 -c 'import json,sys; print(",".join(sorted(d["type"] for d in json.load(open(sys.argv[1])))))' "$work/conn.json")
echo "providers: $providers"

# Every advertised provider must answer a connection test against a closed port with a
# connection error (HTTP 200), never with a server error: a driver that cannot start on this
# JVM (a missing class, the wrong variant of a multi-release class) surfaces as HTTP 500.
IFS=',' read -ra provider_list <<< "$providers"
# one parameter set that every provider accepts (Snowflake and Athena need theirs to build a URL)
test_params='"parameters":{"server":"127.0.0.1","port":9,"db":"x","ssl":false,"region":"us-east-1",
  "accountLocator":"x","cloud":"aws","warehouse":"x","projectId":"x","S3OutputLocation":"s3://x/y"},
  "credentials":{"parameters":{"login":"u","password":"p","accessKey":"AKIAX","secretKey":"x"}}'
for p in "${provider_list[@]}"; do
  curl -s --retry 2 --retry-all-errors -o "$work/test-$p.txt" -w '%{http_code}' --max-time 180 -X POST "$url/test" \
    -H 'Content-Type: application/json' --data-binary "{\"dataSource\":\"$p\",$test_params}" \
    > "$work/test-$p.code" &
done
wait
for p in "${provider_list[@]}"; do
  [ "$(cat "$work/test-$p.code")" = "200" ] \
    || fail "provider $p: connection test answered HTTP $(cat "$work/test-$p.code"): $(head -c 400 "$work/test-$p.txt")"
done
echo "connection test: ${#provider_list[@]} providers answer"

# POST /query and check the JSON header of the binary reply: no error, expected row count.
query() {
  local label=$1 body=$2 rows=$3 out="$work/$1.bin"
  curl -sf -X POST "$url/query" -H 'Content-Type: application/json' --data-binary "$body" -o "$out" \
    || fail "$label: /query request failed"
  python3 - "$out" "$rows" "$label" <<'PY'
import json, struct, sys
data = open(sys.argv[1], 'rb').read()
# d42 string header: uint16 type code, float64 (LE) byte length, UTF-8 JSON
length = int(struct.unpack_from('<d', data, 2)[0])
header = json.loads(data[10:10 + length].decode('utf-8'))
label = sys.argv[3]
if header.get('errorMessage'):
    sys.exit('%s: query failed: %s' % (label, header['errorMessage']))
if header.get('rows') != int(sys.argv[2]):
    sys.exit('%s: expected %s rows, got %s' % (label, sys.argv[2], header.get('rows')))
print('%s: %d rows x %d columns, %d bytes' % (label, header['rows'], header['columns'], header['blobLength']))
PY
}

if [ "$flavor" = "main" ]; then
  for p in Access Postgres MariaDB; do
    [[ ",$providers," == *",$p,"* ]] || fail "provider $p is not advertised"
  done

  # UCanAccess (memory=false) writes its HSQLDB mirror next to the .mdb; northwind/ is read-only
  docker exec "$name" cp /home/grok/northwind/northwind.mdb /tmp/northwind.mdb
  query access '{"id":"smoke-access","options":{},"func":{"#type":"DataQuery","name":"products","params":[],
    "query":"select count(*) as n from Products",
    "connection":{"dataSource":"Access","parameters":{"db":"/tmp/northwind.mdb"}}}}' 1

  # SQLite is not an HTTP provider; drive the shaded sqlite-jdbc (JNI) in the image's JVM
  # through JdbcProbe to prove its musl native loads and queries.
  sqlite=$(docker exec "$name" java @jvm.options -cp grok_connect.jar grok_connect.utils.JdbcProbe \
    jdbc:sqlite:/home/grok/northwind/Northwind.sl3 --sql 'select count(*), sqlite_version() from Products') \
    || fail "sqlite: native driver query failed: $sqlite"
  echo "sqlite: $sqlite"
  [[ "$sqlite" == "77|"* ]] || fail "sqlite: expected 77 products"

  # Athena v3 needs SDK classes Maven does not publish (athenastreaming); without them every
  # connection dies in ConnectionConfiguration with a linkage error (JdbcProbe exit code 1).
  # Fake keys against a closed local port must fail on the network instead (exit code 2).
  athena_rc=0
  docker exec "$name" java @jvm.options -cp 'grok_connect.jar:lib/*' grok_connect.utils.JdbcProbe \
    'jdbc:athena://Region=us-east-1;' User=AKIASMOKETEST Password=smoke \
    OutputLocation=s3://smoke/results/ AthenaEndpoint=https://127.0.0.1:9 || athena_rc=$?
  [ "$athena_rc" -ne 1 ] || fail "athena: driver classes missing from the image"

  query postgres '{"id":"smoke-postgres","options":{},"func":{"#type":"DataQuery","name":"pg","params":[],
    "query":"select g as id, md5(g::text) as label, now() as ts from generate_series(1, 1000) g",
    "connection":{"dataSource":"Postgres","parameters":{"server":"localhost","port":5432,"db":"smoke"},
    "credentials":{"parameters":{"login":"smoke","password":"smoke"}}}}}' 1000
  # one row, so the value is written verbatim whatever string encoder the column picks
  query postgres_utf8 '{"id":"smoke-utf8","options":{},"func":{"#type":"DataQuery","name":"utf8","params":[],
    "query":"select '\''Grüße ®'\'' as s",
    "connection":{"dataSource":"Postgres","parameters":{"server":"localhost","port":5432,"db":"smoke"},
    "credentials":{"parameters":{"login":"smoke","password":"smoke"}}}}}' 1
  grep -aq 'Grüße ®' "$work/postgres_utf8.bin" || fail "postgres: UTF-8 string did not survive the round trip"
  echo "postgres: UTF-8 round trip OK"
else
  [ "$providers" = "Impala,Neptune" ] || fail "extended image must advertise exactly Impala,Neptune"
fi

if docker logs "$name" 2>&1 | grep -E 'UnsatisfiedLinkError|Error relocating|SIGSEGV'; then
  fail "native library errors in the container log"
fi

echo "::group::bundled native libraries (musl loader check, informational)"
docker exec "$name" sh -c '
  cd /tmp && rm -rf natives && mkdir natives && cd natives
  for jar in "$GROK_CONNECT_DIR"/grok_connect.jar "$GROK_CONNECT_DIR"/lib/*.jar; do
    unzip -l "$jar" 2>/dev/null | awk "{print \$4}" | grep -E "\.so(\.[0-9]+)*$" | \
      grep -viE "aarch|arm|ppc|s390|riscv|i386|x86/|x86_32|linux32|linux-x86/|loongarch|mips|sparc|freebsd|sunos|solaris|aix|android|osx|mac|darwin|windows" | \
    while read -r so; do
      d=$(basename "$jar")
      mkdir -p "$d" && unzip -o -q "$jar" "$so" -d "$d" 2>/dev/null || continue
      echo "== $d!$so"
      /lib/ld-musl-x86_64.so.1 --list "$d/$so" 2>&1 | grep -E "not found|Error" || echo "   resolves on musl"
    done
  done
  cd /tmp && rm -rf natives'
echo "::endgroup::"

echo "SMOKE OK ($flavor)"
