#!/usr/bin/env bash
# Downloads the Crux ddt library crux_ddt.json names, checked by its sha256 (README.md beside this file).
#   native/fetch.sh x64-musl jdbc/native/libcrux_ddt.so     # the JDBC image: Alpine
#   native/fetch.sh x64 adbc/native/libcrux_ddt.so          # the ADBC image: glibc
# The release is private: GH_TOKEN reads it. With no token or no release pinned it says so and succeeds: the
# connectors work without the library.
set -euo pipefail
arch="$1" dest="$2"
pin="$(dirname "$0")/crux_ddt.json"
repo=$(jq -r .repo "$pin") tag=$(jq -r '.tag // empty' "$pin") sha256=$(jq -r --arg a "$arch" '.sha256[$a] // empty' "$pin")
if [[ -z "$tag" || -z "$sha256" ]]; then echo "No Crux ddt release is pinned for $arch: building without it"; exit 0; fi
if [[ -z "${GH_TOKEN:-}" ]]; then echo "No GH_TOKEN: building without the Crux ddt library"; exit 0; fi

# the token goes to curl on its standard input, not in its arguments
get() { curl -fsSL --retry 4 -H "Accept: $1" -H @- "$2" <<<"Authorization: Bearer $GH_TOKEN"; }
url=$(get application/vnd.github+json "https://api.github.com/repos/$repo/releases/tags/$tag" \
  | jq -er --arg n "libcrux_ddt-linux-$arch.so" '.assets[] | select(.name == $n) | .url')
get application/octet-stream "$url" > "$dest.part"
echo "$sha256  $dest.part" | sha256sum -c - >/dev/null || { rm -f "$dest.part"; echo "$tag $arch: sha256 differs from crux_ddt.json" >&2; exit 1; }
mv "$dest.part" "$dest"
echo "$dest ($tag, sha256 $sha256)"
