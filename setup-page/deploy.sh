#!/usr/bin/env bash
# Uploads public/ plus version.txt (the commit) to Cloudflare Pages. Run by .github/workflows/deploy-page.yml; by
# hand only as a fallback (README.md, "Deploy"). Needs `npm ci`, CLOUDFLARE_API_TOKEN and CLOUDFLARE_ACCOUNT_ID.
set -euo pipefail
cd "$(dirname "$0")"
project=wristcards-setup

fail() { echo "error: $*" >&2; exit 1; }
commit=$(git rev-parse HEAD)
[ -z "$(git status --porcelain -- .)" ] || fail "setup-page/ has uncommitted changes"
git merge-base --is-ancestor "$commit" origin/main || fail "$commit is not on main"

tmp=$(mktemp -d)
trap 'rm -rf "$tmp"' EXIT
# From the commit, not from the directory: a file that git ignores must not go online.
git archive "$commit" public | tar -x -C "$tmp"
echo "$commit" > "$tmp/public/version.txt"
npx --no-install wrangler pages deploy "$tmp/public" --project-name "$project" --branch main \
  --commit-hash "$commit" --commit-message "Setup page $commit"
