#!/usr/bin/env bash
# Builds the page's image, runs it as restricted as README.md recommends, and compares it with the repository through
# ci/setup_page_verify.sh. That script wants a commit on main, so it runs in a throwaway repository with the same files.
set -euo pipefail
cd "$(dirname "$0")/../.."

name=wristcards-setup-test
tmp=$(mktemp -d)
trap 'docker rm -f "$name" > /dev/null 2>&1 || true; rm -rf "$tmp"' EXIT
mkdir "$tmp/ci"
cp -R setup-page "$tmp/"
rm -rf "$tmp/setup-page/node_modules"
cp ci/setup_page_verify.sh "$tmp/ci/"
git=(git -C "$tmp" -c user.name=test -c user.email=test@example.org)
"${git[@]}" init -q
"${git[@]}" add -A
"${git[@]}" commit -qm test
commit=$("${git[@]}" rev-parse HEAD)
"${git[@]}" update-ref refs/remotes/origin/main "$commit"

docker build --build-arg COMMIT="$commit" -t "$name" "$tmp/setup-page"
docker run -d --name "$name" -p 127.0.0.1::8080 --read-only --tmpfs /tmp:size=8m,mode=1777 --cap-drop ALL \
  --security-opt no-new-privileges --memory 64m "$name"
timeout 60 sh -c "until [ \"\$(docker inspect -f '{{.State.Health.Status}}' $name)\" = healthy ]; do sleep 1; done" ||
  { docker logs "$name"; exit 1; }
origin=http://$(docker port "$name" 8080 | head -1)
"$tmp/ci/setup_page_verify.sh" --commit "$commit" "$origin"

fail() { echo "error: $*" >&2; exit 1; }
# Scripts need a JavaScript type (nosniff), other paths do not exist, and an error has the headers too.
curl -sI "$origin/app.js" | grep -qiE '^content-type: (text|application)/javascript' || fail "app.js: wrong type"
for path in _headers nothing-here ../nginx.conf; do
  answer=$(curl -si --path-as-is "$origin/$path")
  grep -qE '^HTTP/1.1 40[04]' <<< "$answer" || fail "/$path is served"
done
curl -si "$origin/nothing-here" | grep -qi '^content-security-policy: ' || fail "an error has no headers"
curl -s "$origin/?probe" > /dev/null
[ -z "$(docker logs "$name" 2>&1)" ] || { docker logs "$name"; fail "the container logs requests"; }
echo "ok: container"
