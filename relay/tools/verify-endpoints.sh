#!/usr/bin/env bash
# Checks a signed list of relays and pages (relay/MANIFEST.md) as strictly as the app does. Needs only bash and openssl.
#
#   verify-endpoints.sh [--allow-expired] <list> [<key id>=<public key, DER in base64> ...]
#
# Without keys it takes the ones pinned in the app (ENDPOINT_LIST_KEYS in SetupEndpoints.kt). Every signature must be
# valid, so a list that passes is accepted whichever of the keys an app knows. --allow-expired only warns about
# an expired list: for CI, where a date must not fail unrelated pull requests.
set -euo pipefail
export LC_ALL=C

fail() { echo "error: $*" >&2; exit 1; }
warn() { if [ -n "${GITHUB_ACTIONS:-}" ]; then echo "::warning::$*"; else echo "warning: $*" >&2; fi; }

allow_expired=false
if [ "${1:-}" = --allow-expired ]; then allow_expired=true; shift; fi
[ $# -ge 1 ] || fail "usage: $0 [--allow-expired] <list> [<key id>=<public key> ...]"
list=$1; shift
[ -f "$list" ] || fail "no such file: $list"

keys=$(for key in "$@"; do echo "$key"; done)
if [ -z "$keys" ]; then
  app="$(dirname "$0")/../../app/src/main/java/de/mcdax/wristcards/SetupEndpoints.kt"
  [ -f "$app" ] || fail "no keys given and no $app"
  keys=$(sed -nE 's/^ *"([a-z0-9]+)" to "([A-Za-z0-9+\/=]+)",?$/\1=\2/p' "$app")
  [ -n "$keys" ] || fail "no keys given and none pinned in SetupEndpoints.kt"
fi

# The app only takes pages next to its own one, i.e. right below the same domain.
own=$(sed -nE 's#^wristcards\.setupPageOrigin=https://[^.]+\.(.+)$#\1#p' "$(dirname "$0")/../../gradle.properties")
[ -n "$own" ] || fail "no setupPageOrigin in gradle.properties"
# The app drops a relay that has a built-in one's id but another address.
builtin=$(sed -nE 's#^wristcards\.setupRelay([A-Z])=(https://.+)$#\1 \2#p' "$(dirname "$0")/../../gradle.properties" | tr '[:upper:]' '[:lower:]')

tmp=$(mktemp -d)
trap 'rm -rf "$tmp"' EXIT

[ "$(wc -c < "$list")" -le 4096 ] || fail "larger than 4096 bytes"
[ "$(tr -d '\n -~' < "$list" | wc -c)" -eq 0 ] || fail "only printable ASCII and LF line ends are allowed"
[ "$(tail -c 1 "$list" | wc -l)" -eq 1 ] || fail "the last line has no line end"

url='^https://([a-z0-9]([a-z0-9-]{0,61}[a-z0-9])?(\.[a-z0-9]([a-z0-9-]{0,61}[a-z0-9])?)*)(:([1-9][0-9]{0,4}))?$'
number='^[1-9][0-9]{0,17}$'
n=0; relays=0; pages=" "; signatures=0; ids=" "; serial=; expires=
while IFS= read -r line; do
  n=$((n + 1))
  if [ $n -eq 1 ]; then
    [ "$line" = "wristcards-endpoints 1" ] || fail "line 1 must be: wristcards-endpoints 1"
  elif [ $n -eq 2 ]; then
    serial=${line#serial }
    [ "$line" = "serial $serial" ] && [[ "$serial" =~ $number ]] || fail "line 2 must be: serial <number>"
  elif [ $n -eq 3 ]; then
    expires=${line#expires }
    [ "$line" = "expires $expires" ] && [[ "$expires" =~ $number ]] || fail "line 3 must be: expires <Unix seconds>"
  elif [ $signatures -eq 0 ] && [ "$pages" = " " ] && [[ "$line" =~ ^relay\ ([a-z0-9]{1,4})\ ([^ ]+)$ ]]; then
    rid=${BASH_REMATCH[1]}; address=${BASH_REMATCH[2]}
    [[ "$address" =~ $url ]] && [ ${#BASH_REMATCH[1]} -le 253 ] && [ "${BASH_REMATCH[6]:-1}" -le 65535 ] ||
      fail "line $n: not a plain https address: $address"
    case "$ids" in *" $rid "*) fail "line $n: relay id $rid twice" ;; esac
    known=$(sed -n "s/^$rid //p" <<< "$builtin")
    [ -z "$known" ] || [ "$known" = "$address" ] || fail "line $n: relay $rid is built into the app as $known"
    ids="$ids$rid "
    relays=$((relays + 1))
  elif [ $signatures -eq 0 ] && [ $relays -gt 0 ] && [[ "$line" =~ ^page\ ([^ ]+)$ ]]; then
    address=${BASH_REMATCH[1]}
    [[ "$address" =~ $url ]] && [ "$address" = "https://${BASH_REMATCH[1]%%.*}.$own" ] || fail "line $n: not a page address the app accepts (https://<name>.$own): $address"
    case "$pages" in *" $address "*) fail "line $n: page $address twice" ;; esac
    pages="$pages$address "
  elif [ $relays -gt 0 ] && [[ "$line" =~ ^sig\ ([a-z0-9]+)\ ([A-Za-z0-9+/]+=*)$ ]]; then
    id=${BASH_REMATCH[1]}; signature=${BASH_REMATCH[2]}
    [ $signatures -gt 0 ] || head -n $((n - 1)) "$list" > "$tmp/body"
    signatures=$((signatures + 1))
    key=$(sed -n "s/^$id=//p" <<< "$keys")
    [ -n "$key" ] || fail "line $n: unknown key $id"
    printf '%s' "$key" | openssl base64 -d -A > "$tmp/key.der"
    printf '%s' "$signature" | openssl base64 -d -A > "$tmp/sig.der"
    [ "$(openssl base64 -A < "$tmp/sig.der")" = "$signature" ] || fail "line $n: not proper base64"
    openssl pkey -pubin -inform DER -in "$tmp/key.der" -out "$tmp/key.pem" 2> /dev/null || fail "key $id cannot be read"
    openssl dgst -sha256 -verify "$tmp/key.pem" -signature "$tmp/sig.der" "$tmp/body" > /dev/null 2>&1 ||
      fail "line $n: the signature of $id does not match"
  else
    fail "line $n is not allowed here: $line"
  fi
done < "$list"
[ $relays -ge 1 ] && [ $relays -le 8 ] || fail "1 to 8 relays are allowed, found $relays"
[ "$(wc -w <<< "$pages")" -le 4 ] || fail "at most 4 pages are allowed"
[ $signatures -ge 1 ] || fail "not signed"

left=$((expires - $(date +%s)))
if [ $left -le 0 ]; then
  $allow_expired || fail "expired"
  warn "The list has expired, watches ignore it. Sign a new one: relay/MANIFEST.md"
elif [ $left -lt $((60 * 86400)) ]; then
  warn "The list expires in $((left / 86400)) days. Sign a new one: relay/MANIFEST.md"
fi
echo "ok: serial $serial, relays:$ids(pages: $(wc -w <<< "$pages" | tr -d ' '), signatures: $signatures, days left: $((left / 86400)))"
