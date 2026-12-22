#!/usr/bin/env bash
# Signs the list of relays and pages (relay/MANIFEST.md), on the maintainer's machine only. Needs only bash and openssl.
#
#   sign-endpoints.sh <list> <key id>=<private key file> [<key id>=<private key file> ...]
#
# Replaces the signatures in the list. The file stays as it was if anything is wrong with it. Key files are only
# read, never copied; keep them outside the repository.
set -euo pipefail
export LC_ALL=C

fail() { echo "error: $*" >&2; exit 1; }
[ $# -ge 2 ] || fail "usage: $0 <list> <key id>=<private key file> ..."
list=$1; shift
[ -f "$list" ] || fail "no such file: $list"

tmp=$(mktemp -d)
trap 'rm -rf "$tmp"' EXIT
sed '/^sig /d' "$list" > "$tmp/body"
cp "$tmp/body" "$tmp/signed"
public=()
for arg in "$@"; do
  id=${arg%%=*}; key=${arg#*=}
  [[ "$arg" =~ ^[a-z0-9]+=. ]] || fail "not <key id>=<private key file>: $arg"
  [ -f "$key" ] || fail "no such key file: $key"
  openssl ec -in "$key" -noout -text 2> /dev/null | grep -q prime256v1 || fail "$key is not an ECDSA P-256 private key"
  openssl dgst -sha256 -sign "$key" -out "$tmp/sig" "$tmp/body"
  echo "sig $id $(openssl base64 -A < "$tmp/sig")" >> "$tmp/signed"
  public+=("$id=$(openssl ec -in "$key" -pubout -outform DER 2> /dev/null | openssl base64 -A)")
done
"$(dirname "$0")/verify-endpoints.sh" "$tmp/signed" "${public[@]}"
cat "$tmp/signed" > "$list"
