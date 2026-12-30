# Grok Connect changelog

# Unreleased

* Faster streamed queries, JDBC and ADBC: with the optional native library (`native/README.md`) and a Datlas that asks for it (`d42Level`), string columns are written compressed, so chunks are smaller and the browser keeps them compressed. Without either, the output is as before
* JDBC: columns of a chunk are encoded in parallel, up to three chunks are prepared while one is sent, and a chunk is gzipped in parallel slices (one gzip member); slices that do not compress are stored
* JDBC: under load, queries take turns: columns and gzip slices are encoded by a thread per CPU in the order they came, not on the common pool, where some queries waited for several others. A few rows of long strings are encoded in parallel too
* JDBC: zlib's state is reused between gzip slices
* The native library is `ddt-ffi-v6`: columns of long strings are compressed about 1.5 times faster
* Postgres: text, numbers, dates and timestamps are read from the bytes the server sent, on the threads that encode the columns, not on the one that fetches rows
* Fixed: dates after the year 32767 wrapped to another year
* ADBC: chunks are written as d42, so Datlas relays them instead of decoding Arrow; results with binary, time or nested columns still go as Arrow IPC. 64-bit integers that fit arrive as `int`, as JDBC does (`int8AsInt32`)
* ADBC fixed: an error while encoding a chunk ended the result early and reported it as complete

# grok_connect_adbc 0.1.4

* Security: CVE-2026-111497 (Critical, Brotli decoder) fixed in the Snowflake driver: andybalholm/brotli 1.2.6 → 1.3.0
* Security: Go toolchains 1.27.4 → 1.27.5 (Snowflake) and 1.26.11 → 1.26.12 (BigQuery) for the standard-library CVEs (CVE-2026-97044, -97047, -97048, -97049, -97050, -97053); BigQuery driver dependencies x/net 0.62.0 → 0.65.0, klauspost/compress 1.19.1 → 1.21.0 (CVE-2026-116591), x/crypto 0.61.0, x/sys 0.51.0, x/text 0.45.0
* Security: rebuilt on the current Wolfi packages: OpenSSL 4.0.3-r8 → 4.0.4 (13 CVEs), glibc 2.44-r25 → r37

# 3.0.3

* Security: rebuilt on the current Alpine packages: BusyBox 1.37.0-r35 (CVE-2026-124747, CVE-2026-38755)

# 3.0.2

* Security (grok_connect_extended): the rebuilt Amazon Neptune JDBC driver pins commons-configuration2 2.9.0 → 2.15.1 (CVE-2024-29131, CVE-2024-29133, CVE-2026-45205), commons-lang3 3.11 → 3.22.0 and commons-text 1.10.0 → 1.15.0, and drops commons-lang 2.4 (CVE-2025-48924, no 2.x fix) by moving Calcite's aggdesigner-algorithm 6.0 → 6.1, which uses commons-lang3

# 3.0.1

* Security (grok_connect_extended): Amazon Neptune JDBC driver 3.0.3 is now built from its Maven Central jar by the new `neptune` module instead of shipping AWS's `-all.jar`, with the same class relocations and patched dependencies: Netty 4.1.94/4.1.101 → 4.1.142 (including the copy inside the Neo4j driver, 4.4.12 → 4.4.28; CVE-2026-75595 and the other Netty CVEs), Jackson 2.14.1 → 2.18.13, TinkerPop's shaded Jackson 2.14.0 → 2.18.12 (gremlin-shaded 3.7.8), Jena 3.17.0 → 4.2.0 (CVE-2021-39239), Guava 33.7.2, protobuf 3.25.9, commons-compress 1.28.0, commons-io 2.22.0, commons-beanutils 1.11.0, HttpComponents 5.4.3, json-smart 2.5.2; ion-java 1.0.2 (unused by the SigV4 signer) is dropped
* Security (grok_connect_extended): Cloudera Impala JDBC 2.6.30 → 2.6.44 (bundled Jackson 2.13.4 → 2.21.8)
* Security: gRPC 1.67.1 → 1.86.0 in `lib/` for BigQuery (grpc-netty-shaded, CVE-2025-55163), protobuf-java 3.25.5 → 3.25.9 there. The server jar no longer bundles gRPC 1.51.0 from the Hive metastore client: first on the classpath, it had replaced the `lib/` gRPC that BigQuery's Storage Read API runs on, and no scanner saw it (gRPC jars carry no `pom.properties`)

# 3.0.0

* Java 25: grok_connect and grok_connect_extended are compiled for and run on Java 25 (Eclipse Temurin 25 JRE on the same minimal Alpine root; the builder is `maven:3.9-eclipse-temurin-25` instead of `datagrok/openjdk:8`). Kotlin 1.6.21 → 2.5.0, Mockito 4 → 5, compiler/shade/surefire plugins updated. The JVM switches the Java 8 era drivers need (`--add-opens`, native access) live in `jvm.options`, which the image entrypoint, `grok_connect.sh` / `.cmd` and the tests share. Building from source now needs JDK 25. The image smoke test drives SQLite and Athena through the new `grok_connect.utils.JdbcProbe` class (Nashorn is gone from the JDK)
* MongoDB on Java 25: the driver runs its queries on the standalone Nashorn engine (`org.openjdk.nashorn`), since the JDK no longer has one
* Fixed: several first connections to different databases arriving together right after a start could hang forever (driver loading deadlocked); the drivers are now loaded once at startup
* Databricks: the open-source driver, databricks-jdbc 2.8.7 → 3.5.0 (Apache-2.0, same driver class; it bundles a relocated Jackson 2.18.12, so the CVE-2026-110879 fix covers its copy too). It negotiates post-quantum TLS (X25519MLKEM768) on Java 25 where the Simba-based driver offered only TLS 1.2, and streams large results into Arrow instead of holding them in memory. Still the Thrift protocol (`UseThriftClient=1`, the driver default). Download threads are now `cloudFetchThreadPoolSize` (default 10); a connection string that sets `MaxResultFileDownloadThreads` keeps its value. The driver's telemetry to Databricks is off unless the connection string sets `EnableTelemetry`
* Security: Jackson 2.18.11 → 2.18.13 in the server jar and in `lib/` (CVE-2026-110879, a PolymorphicTypeValidator bypass through generic type arguments; grok_connect enables no polymorphic default typing)

# 2.8.13

* Fixed: Hive and Hive2 (a Spark Thrift server too) quoted names with SQL Server brackets, so a table opened from the Browse tree failed with `Syntax error at or near '['`; they now use backticks
* Fixed: browsing a Hive or Hive2 schema failed with `Method not supported` — the driver has no foreign-key metadata, and Hive declares none; the provider now answers with no foreign keys
* Fixed: `OutOfMemoryError` with several large string results at once: chunks are sized by the larger of in-heap and serialized bytes per row, at most 100,000 rows
* The fetch pipeline (`grok.connect.pipelineFetch`) is off by default on a single processor
* Binary columns are converted to text about 4× faster
* Databricks: schema browsing detects Unity Catalog once per connection
* Databricks: `MaxResultFileDownloadThreads` defaults to 10 unless the connection sets it

# 2.8.12

* Fixed: a string pattern on an array or `jsonb` column failed with `function lower(...) does not exist` ([core#1525](https://github.com/datagrok-ai/core/issues/1525))
* Security: removed the stale `lib/json-20240303.jar` (CVE-2026-59171) — `org.json` 20260719 is already part of the server jar, which is first on the classpath

# 2.8.11

* Fixed: SSL connections timed out since 2.8.8 — the Alpine image lacked `libgcc`, so Java had no EC crypto for TLS

# 2.8.10

* Fixed: `decoding null: encoder 4 not found` (or 5/6) on Datagrok 1.27.x and older — `grok.connect.writerLevel` now defaults to `1`, so the new encoders that only 1.28+ reads are off

# 2.8.9

* Fixed: every Athena connection (including "Test") failed since 2.8.0 with `BootstrapMethodError: NoClassDefFoundError: software/amazon/awssdk/services/athenastreaming/AthenaStreamingAsyncClient` — the lean athena-jdbc 3.8.0 jar needs the AthenaStreaming SDK client, which AWS ships only inside `athena-jdbc-3.8.0-with-dependencies.jar`; that package now lives in `lib/athena-jdbc-3.8.0-athenastreaming.jar`, and the image smoke test opens an Athena connection
* Fixed: Athena datetime parameters and patterns (e.g. `before 1/1/2022`) failed with `INVALID_LITERAL` — they are now sent as Trino `TIMESTAMP 'yyyy-MM-dd HH:mm:ss.SSS'` literals in UTC
* Fixed: the first Athena query after a grok_connect restart timed out — the driver's first connection loads the AWS SDK (~40 s cold), so Athena pools now wait up to 2 minutes for a connection
* Security: the Athena secret key no longer appears in connection pool names, logs and pool-timeout error messages
* Deprecated: 2.8.0 – 2.8.8 — Athena cannot connect on any of them; upgrade to 2.8.9 (no other behaviour change, every newer Datlas option stays opt-in)

# 2.8.8

* Security: runtime image moved from `datagrok/openjdk:8` (Ubuntu 22.04, JDK 8u302) to a minimal Alpine 3.24 root (musl, busybox, zlib; no apk-tools/OpenSSL) with the Eclipse Temurin 8u504 JRE, which drops every Ubuntu OS finding; mariadb-java-client 3.5.10 → 3.5.11; CI now smoke-tests both images (SQLite native driver, Postgres, UTF-8) before publishing; hadoop-auth's Kerby modules 2.0.3 → 2.1.2 (CVE-2026-57914)
* Fixed: the HTTP `/query` route failed every successful query with `UnsupportedTemporalTypeException: ClockHourOfAmPm` (formatted a `LocalDate` with an hours pattern); the streaming `/query_socket` path was not affected

# 2.8.7

* Security: Databricks JDBC 2.8.3 → 2.8.7, Jackson 2.18.9 → 2.18.11, Guava 33.7.2-jre (also inside hadoop-shaded-guava 1.6.0), lz4-java 1.11.4; dropped the unused auto-value jar and the base image's Maven from the runtime image
* ADBC image (grok_connect_adbc 0.1.1): grpc 1.83.2, x/crypto 0.55.0, x/net 0.58.0, x/text 0.41.0

# 2.8.6

* SQL text (queries, mutations, DDL) is logged only for debug calls or when Datlas sends `logQueryText`; it used to be logged at INFO for every call
* Passwords, tokens and secrets in JDBC URLs and custom connection strings (e.g. Virtuoso `PWD=`) are masked in logs and in the Hikari pool name
* Logging: root logger at INFO (was DEBUG) and `com.zaxxer.hikari` at INFO (was ALL); `grok_connect` stays at DEBUG for the per-call debug stream, while stdout is filtered to `GROK_CONNECT_LOG_LEVEL` (default INFO)
* Writes: `UpdateRows`/`DeleteRows.expectAffected` — a keyed update or delete that touches a different number of rows than expected raises before commit, so the whole batch rolls back and the row error reads `affected` with the count it did touch; `DataSource.supportsExpectAffected` advertises it alongside `supportsWrite`

# 2.8.5

* Query failures carry `errorType` (`user` | `internal`): database, network and cancellation errors are `user`, grok_connect's own failures (NPE, missing driver class, ...) are `internal`
* GROK-20907: Databricks: Added optional Schema connection field
* Fixed: Cassandra `FLOAT` and `TINYINT` columns failed with `CodecNotFoundException` — the typed fast reads ask the driver to widen to `Double`/`Integer`, which it refuses, so the provider now reads those through `getObject` and the converter chain
* Streaming: typed JDBC fast reads (`getInt`/`getDouble`/`getString`/... instead of `getObject` + conversion for the common column types, `ResultSetManager.readFast`)
* Streaming: `int8AsInt32` query option - bigint columns travel as `int` while every value fits int32; the downcast is opt-in, sticky once a value overflows and survives chunk boundaries (`detach` carries the flag)
* Streaming: next fetch size is derived from the previous chunk's serialized bytes/row instead of the in-memory estimate; the measurement is snapshotted when the fetch is scheduled (chunk k feeds fetch k+2 single-task, k+3 pipelined); `MAX_FETCH_SIZE` raised to 500000 rows
* Serialization: cost-based int and datetime encoder selection (RLE / sequence-pattern / bit-packed list, `dateTime:int`) with Dart-fixture goldens; no d42 VERSION bump
* Streaming: chunks are gzipped in grok_connect when Datlas sends `compressChunks` (`gzipLevel`, default 1); announced as `DATAFRAME PART SIZE: <n> gzip=true` and passed through by Datlas
* Streaming: two-stage pipeline - fetch(k+2) runs in parallel with serialize+gzip(k+1) while chunk k is sent; `-Dgrok.connect.pipelineFetch=false` restores the single-task path; closing mid-stream flags the query cancelled and waits (up to 5 s) for the in-flight fetch before releasing the connection
* Debug: `COLUMN SIZES` line (per-column bytes/gz/encoder) after the serialize END marker; per-column encode `ms` only with the `columnTimings` query option
* Fixed: Hive2 could not run a single query since 2.8.0 — reconstructing hive-jdbc 4.0.1's dropped runtime deps missed `hive-serde`, so the driver died on `NoClassDefFoundError: org/apache/hadoop/hive/serde2/thrift/Type`, and `hive-standalone-metastore-common` pulled the shaded `hadoop-client-api` (whose `Configuration` resolves `org.apache.hadoop.shaded.*` out of the absent `hadoop-client-runtime`) alongside the unshaded `hadoop-common`
* Fixed: Postgres `interval` columns lost their zero-valued units (`1 years 5 mons 5 days` instead of `1 years 5 mons 5 days 0 hours 0 mins 0.0 secs`) after the 2.8.0 driver refresh — pgjdbc 42.7.13 rewrote `PGInterval.toString()`; the six-unit rendering is now pinned in `PgIntervalTypeConverter` instead of coming from the driver
* Fixed: the shaded jar failed every hostname lookup on JDK >= 18 (dnsjava's `java.net.spi.InetAddressResolverProvider` service entry pointed at a multi-release class the shade drops); the entry is now excluded
* Fixed: `grok_connect.cmd` / `grok_connect.sh` put `lib/*` before the jar on the classpath, letting a driver's bundled SLF4J shadow the shaded one
* `initConnectFetchSize` with a non-numeric value (e.g. `"10 MB"`, which only `connectFetchSize` accepts) now fails with a clear message instead of a bare `NumberFormatException`

# 2.8.4

* GROK-20712: Fixed the main image registering zero providers — the newline `printf` writes into `providers.conf` for the default empty allowlist parsed as an empty set instead of "all providers", so every DB test failed with "Provider Postgres not found" since 2.8.3

# 2.8.3

* GROK-20712: Provider allowlist is now baked into the image at build time (`providers.conf` written by the Dockerfile `FLAVOR` layer from the `GROK_CONNECT_PROVIDERS` build arg) instead of being read from a runtime env variable, so the main/extended provider partition cannot be overridden at deploy time

# 2.8.2

* GrokConnect: ClickHouse: Fix "Execution failed" against ClickHouse >= 26

# 2.8.1

* GROK-18695: jackson 2.18.8 → 2.18.9 (pom bom + BigQuery companion lib jars; CVE-2026-59889, GHSA-mhm7-754m-9p8w)
* GROK-18695: Removed the dead Hive1 (HiveServer1) dependency tree (`hive-jdbc:0.7.1-cdh3u6` pom-type + `cassandra-thrift`) — the provider has shipped without its driver class and is probe-de-advertised; drops commons-lang 2.5 and the 2011-era transitives from the shaded jar

# 2.8.0

* GROK-18695: Split into two images built from one codebase: `datagrok/grok_connect` (main — all providers on lean or patched drivers) and `datagrok/grok_connect_extended` (opt-in; quarantines the drivers with unfixable CVE surface: Amazon Neptune 3.0.3 and Cloudera Impala). Docker `FLAVOR` build arg prunes `lib/`; runtime provider set = `GROK_CONNECT_PROVIDERS` env allowlist (empty = all) intersected with a driver-presence probe, so a provider whose driver jar is absent is never advertised on `/conn`
* ProviderManager: reflective, fault-tolerant provider registration (a broken/missing provider logs a warning instead of failing startup). HBase and Hive (HiveServer1) are no longer advertised — both have shipped without their driver classes (Phoenix query server / `org.apache.hadoop.hive.jdbc.HiveDriver`) and could never connect; Hive2 covers all modern Hive servers
* GROK-18695: Driver refresh sweep (keep providers in main image on patched drivers): hive-jdbc + hive-standalone-metastore-common 4.0.0-alpha-2 → 4.0.1 (last Java-8 build; clears hive-service CVE-2024-23945) + explicit hive-service/hive-common/hive-shims-common/hive-service-rpc/libthrift runtime set (the 4.0.1 GA jar no longer declares its runtime deps), hadoop-common 3.4.3, zookeeper pin 3.9.5, postgresql 42.7.13, mysql-connector-j 9.7.0, mariadb 3.5.10, cassandra java-driver 4.17.0, mongodb-driver 3.12.14, sqlite-jdbc 3.53.2.1, Oracle ojdbc8/xdb/xmlparserv2 23.26.3.0.0, SAP ngdbc 2.29.7, terajdbc 20.00.00.58, jackcess 4.0.11, org.json 20260719, dnsjava 3.6.5, nimbus-jose-jwt 9.48, gson 2.14.0, BouncyCastle jdk15on 1.70 → jdk18on 1.85.x
* GROK-18695: jetty 9.4.57 → 9.4.58.v20250814 (newest OSS 9.4; the remaining CVE-2026-2332 has no OSS fix on the Java-8 line and is covered by a reviewed VEX not_affected entry — grok_connect is cluster-internal with datlas as its only client, no HTTP intermediary to desynchronize)
* GROK-18695: Widened the hive-jdbc jline exclusion to `org.jline:*` (drops jline-remote-telnet 3.22.0, GHSA HIGHs)
* GROK-18695: Athena: migrated from the discontinued Simba 2.x driver (`AthenaJDBC42-2.0.35.1000.jar`, embedded jackson 2.14.0 / log4j 2.17.1) to the first-party AWS Athena JDBC v3 driver 3.8.0 (lean jar + AWS SDK v2 from Maven, so netty stays on the patched bom pin). Driver class `com.amazon.athena.jdbc.AthenaDriver`, URL `jdbc:athena://`; credentials now passed as `User`/`Password`/`SessionToken`; `S3OutputLocation`/`Schema`/`S3OutputEncOption` mapped to v3 `OutputLocation`/`Database`/`EncryptionOption`; legacy `SocketTimeout`/`UseResultsetStreaming` jdbc properties translated/dropped; CSE_KMS results fall back to the `GetQueryResults` fetcher
* GROK-18695: Security — driver updates: databricks-jdbc 2.6.40 → 2.8.3 (embeds jackson 2.21.5, clears CVE-2026-54512/13 + log4j 2.20/netty-common 4.1.86 rows), redshift-jdbc42 2.1.0.28 → 2.2.8, mssql-jdbc 12.8.2 → 12.10.2.jre8 (clears CVE-2025-59250), logback 1.2.13 → 1.3.16, netty pins 4.1.135 → 4.1.137.Final (new 2026 netty advisories)
* GROK-18695: Security — removed the unused CData DynamoDB driver jar (provider was already unregistered) and the direct `commons-lang:2.4` dependency (`NotImplementedException` → `UnsupportedOperationException`)
* Fixed `grok_connect.sh` referencing a stale hardcoded jar version
* GROK-18695: Security — added a `<dependencyManagement>` block forcing patched, Java-8-compatible versions of vulnerable transitive dependencies: netty-bom 4.1.135.Final (transitive `netty-codec-http2`/`resolver-dns`/`redis`/…), jackson-bom 2.18.8, protobuf-java 3.25.5, commons-compress 1.26.2, commons-io 2.16.1, commons-beanutils 1.11.0, json-smart 2.5.1, plexus-utils 3.6.1, hadoop-yarn-server-common 3.3.2.
* GROK-18695: Security — second round: nimbus-jose-jwt 9.37.4 (CVE-2025-53864); new pins json-io 4.14.1 (CVE-2023-34610), xmlsec 2.3.4 (CVE-2023-44483), commons-lang3 3.18.0 (CVE-2025-48924), commons-configuration2 2.15.0 (CVE-2024-29131/29133, CVE-2026-45205); excluded `org.jline:jline` (GHSA-2r2c-cx56-8933, GHSA-47qp-hqvx-6r3f) and `hadoop-shaded-protobuf_3_7` (embeds protobuf-java 3.7.1, CVE-2024-7254) from hive-jdbc; BigQuery companion jackson jars in `lib/` bumped 2.14.3 → 2.18.8 (CVE-2026-54512/54513/54514).

# 2.7.0 (2026-07-07)

* Athena: Fixed "No suitable driver found" when connecting with temporary/STS session credentials (register JDBC driver before the direct DriverManager path)

# 2.6.5 (2026-06-22)

* Set default locale to C.UTF-8 for container build

# 2.6.4 (2026-05-18)

* Snowflake: OAuth authentication support
* Generalized lazy OAuth consent for data connectors
* GROK-20093: Per-connector OAuth flavour declared on OAuthSpec (host-suffix rules + RFC 8693 token-exchange specs; removes Databricks-specific knowledge from datlas)
* OAuth scopes moved from Credentials to DataConnection
* Databricks: Added openid scope to OAuth template
* VisualQuery: Fixed BigQuery path qualification
* Skip login/password in JDBC properties when auth method doesn't use them

# 2.6.3 (2026-05-18)

* Fixes list<string> parameters support with punctuation for Snowflake and MSSQL

# 2.6.2 (2026-03-26)

* Snowflake: OAuth (JWT) authentication with per-user identity

# 2.6.1 (2026-03-13)

* Databricks: Federated SSO auth mechanism fix

# 2.6.0 (2026-03-10)

* Database catalogs support (multi-catalog browsing for Postgres, MySQL, MS SQL, Databricks, Snowflake)
* VisualQuery: Cross-catalog joins
* SqlAnnotator: Query annotation with column metadata (types, tags)
* Athena: Exposed UseResultsetStreaming property
* Support bigint in/not in patterns
* Databricks: Improved Unity Catalog detection with fallback logic
* String column encoding speed-up
* Refactored serialization, reduced code size
* Connection pool cleanup and locking improvements
* Remediated ~20 CVEs from vulnerability scan

# 2.5.6 (2025-12-18)

* Databricks: Correction in detection of environment
* Minor fixes and improvements in TableQueries

# 2.5.5 (2025-12-02)

* Athena: Possibility to set socket timeout property in Properties

# 2.5.4 (2025-11-19)

* Databricks: Use meta tables to get info about schemas and tables instead of JDBC ConnectionMeta

# 2.5.3 (2025-11-03)

* Databricks: Oauth2(M-M) scheme support, driver update, schema browsing and visual query fixes

# 2.5.2 (2025-10-02)

* Athena: Fixed STS token usage

# 2.5.1 (2025-09-30)

* Athena: Apply session token when passed

# 2.5.0 (2025-09-19)

* TableQuery: Support joining between different schemas
* BigQuery: Support token resolution
* Postgres, Oracle, Snowflake: Additional driver properties to tune
* DynamoDB: Removed connector from the list, friendly name for ssl

# 2.4.0 (2025-07-24)

* BigQuery: Improved provider support, schem browsing, service account auth
* Fixed bug with duplicated columns in schemas during browsing

## Requires

* Datagrok >= 1.24.0

# 2.3.31 (2025-07-03)

* Snowflake: RSA keys authentication
* TableQuery: Add schema name to join
* Possibility to set port using env variables
* Minor bugs fixes

# 2.3.30 (2025-03-125)

* Memory leaks fixes

# 2.3.29 (2025-02-17)

* Postgres: Set uuid as object

# 2.3.28 (2025-02-12)

* TableQuery: Order by support and having with aggregations
* Bugs fixes and improvements

## Requires

* Datagrok >= 1.24.0

# 2.2.25 (2024-12-02)

* TableQuery: Join supports

# 2.1.20 (2024-09-17)

* Foreign keys retrieval support
* Denodo provider fixes and schema browsing support
* Dependencies bump

# 2.1.19 (2024-08-01)

* Bug fixes in parameters parsing
* Bug fixes in TableQuery
* Disables redundant logging

# 2.1.18 (2024-07-17)

* Bug fixes

# 2.1.17 (2024-04-19)

* Bug fixes

# 2.1.16 (2024-03-20)

* Fix bug with missing last rows of returned DataFrame

# 2.1.15 (2024-03-19)

* Batch mode: use `--batch` for backward compatibility

## 2.1.14 (2024-02-21)

* Increase WebSocket max size of incoming string message

## 2.1.13 (2024-01-19)

### Bug fixes

* Fix empty DataFrame with no columns when no results were returned from the query
* Fix MSSQL credentials expose in logs
* Fix TableQuery. Creates a query with aliases for column names
* Fix blob, clob and nclob display for Oracle
* Fix deadlock when several drivers have been loaded in parallel

## 2.1.12

* Make logging async
* Improve queries logging and debugging

## 2.1.10 - 2.1.11

* Fix categorize()
* Fix NullPointer when update query executed
* Fix Snowflake connection building
* Fix bit type support in columns

## 2.1.9

* Update of Neptune driver version

## 2.1.8 

This release focuses on fixing bugs

### Bug fixes

* Fix connection form of Athena Provider
* Fix exposing sensitive data in logs

## 2.1.7 (2023-07-28)

This release focuses on fixing bugs

### Features

* Add possibility to set log level in command line args when grok connect is starting

### Bug fixes

* Fix connection form of Impala Provider
* Fix datetime parameter set in UTC
* Remove connection pool for Neptune due to memory leak

## 2.1.6 (2023-07-24)

This release focuses on fixing bugs

### Bug fixes

* Fix bug with socket data sending with the size of 100 when fetch size change is not supported
