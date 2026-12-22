#!/usr/bin/env bash
# Compares the live setup page with the repository, byte for byte: every file of setup-page/public at the commit
# that the page's version.txt names, and the headers of _headers. That commit must be on main. Read-only, no secrets;
# needs git with the history of main, and curl.
#
#   ci/setup_page_verify.sh [--commit <sha>] [<origin>]
#
# --commit: the page must be at this commit; waits up to two minutes for it (used right after a deploy).
# It sees what the page serves to this computer; it cannot see files that the repository does not have.
set -euo pipefail
cd "$(dirname "$0")/.."

fail() { echo "error: $*" >&2; exit 1; }
want=
if [ "${1:-}" = --commit ]; then want=${2:?commit missing}; shift 2; fi
origin=${1:-$(sed -nE 's/^  "homepage": "(.*)",$/\1/p' setup-page/package.json)}
[ -n "$origin" ] || fail "no page address"

tmp=$(mktemp -d)
trap 'rm -rf "$tmp"' EXIT

# get <path>: the answer in $tmp/body and $tmp/headers; only 200 counts, redirects are not followed.
get() {
  local code
  code=$(curl -sS --max-time 20 --retry 2 -o "$tmp/body" -D "$tmp/headers" -w '%{http_code}' "$origin/$1") || code=000
  [ "$code" = 200 ] || { echo "/$1: HTTP $code" >&2; return 1; }
}

for try in $(seq "$([ -n "$want" ] && echo 24 || echo 1)"); do
  [ "$try" = 1 ] || sleep "${VERIFY_WAIT:-5}"
  commit=
  if get version.txt; then commit=$(head -c 100 "$tmp/body" | tr -d '\0'); fi
  [ -z "$want" ] || [ "$commit" != "$want" ] || break
done
[[ "$commit" =~ ^[0-9a-f]{40}$ ]] || fail "$origin/version.txt names no commit"
[ -z "$want" ] || [ "$commit" = "$want" ] || fail "the page is at $commit, not at $want"
git merge-base --is-ancestor "$commit" origin/main 2> /dev/null || fail "the page is at $commit, which is not on main"

bad=0
git show "$commit:setup-page/public/_headers" | sed -nE 's/^  ([A-Za-z-]+): (.*)$/\1: \2/p' > "$tmp/want"
[ -s "$tmp/want" ] || fail "no headers in _headers"
files=$(git ls-tree -r --name-only "$commit:setup-page/public")
for file in $files; do
  [ "$file" != _headers ] || continue
  # Cloudflare redirects /index.html to /.
  path=$file; [ "$file" != index.html ] || path=
  if ! get "$path"; then bad=1; continue; fi
  git show "$commit:setup-page/public/$file" > "$tmp/file"
  if cmp -s "$tmp/file" "$tmp/body"; then echo "ok: /$path"; else echo "/$path differs from setup-page/public/$file" >&2; bad=1; fi
  while IFS= read -r header; do
    name=${header%%: *}
    # Exactly one header of this name, with exactly this value.
    got=$(tr -d '\r' < "$tmp/headers" | awk -v name="$name" 'tolower(substr($0, 1, length(name) + 1)) == tolower(name ":")' | sed -E 's/^[^:]*: *//')
    [ "$got" = "${header#*: }" ] || { echo "/$path: $name is \"$got\", expected \"${header#*: }\"" >&2; bad=1; }
  done < "$tmp/want"
done
[ $bad = 0 ] || fail "$origin is not what the repository has at $commit"
echo "ok: $origin is setup-page/public at $commit"
