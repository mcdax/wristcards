# Setup relay

The relay for "Set up on phone" (issue #69): a Cloudflare Worker with one Durable Object per setup session. It
passes exactly one end-to-end encrypted message from the setup page on the phone to the watch and forgets it
again. It never sees the key, so it cannot read what it passes on.

The protocol is specified in [PROTOCOL.md](PROTOCOL.md); this file covers the code, the tests and the deployment.

## Files

| File | Purpose |
|---|---|
| `src/index.js` | Front Worker: routing, validation, CORS, rate limits, token check, reading the POST body. Passes a new internal request without the token to the session object. |
| `src/session.js` | Durable Object `SetupSession`: session state, the WebSocket to the watch (Hibernation API), expiry alarm. |
| `src/protocol.js` | Constants and small helpers: canonical base64url, `sidForToken`, the capped body reader, limits, close codes. |
| `wrangler.jsonc` | Worker configuration: name, Durable Object, rate limits, allowed page origins. No account id, no secrets. |
| `test/*.test.js` | Tests; they run inside `workerd`, the Workers runtime (see below). |
| `vectors-v1.txt` | Test vectors shared with the setup page and the app ([PROTOCOL.md](PROTOCOL.md#10-test-vectors)). |
| `tools/make-vectors.mjs` | Generates and checks `vectors-v1.txt` (test-only crypto in both directions). |
| `tools/probe-watch.mjs` | Post-deploy check: connects to a relay like a watch and expects `ready <n>`. |

Plain JavaScript modules, no runtime dependencies. The development dependencies (`wrangler`, `vitest`,
`@cloudflare/vitest-plugin`) are pinned to exact versions in `package.json` and `package-lock.json`.

## Tests

Needs Node.js 22.19 or newer. No Cloudflare account and no network access to Cloudflare are needed.

```sh
cd relay
npm ci --ignore-scripts
npm run vectors:check   # vectors-v1.txt matches the generator, every case opens as expected
npm test                # all relay tests, inside workerd
```

The tests use `@cloudflare/vitest-plugin` (`cloudflareTest()` in `vitest.config.js`). Requests go through the
Worker's real entry point (`exports.default.fetch()` from `cloudflare:workers`); object internals are reached with
`runInDurableObject` and alarms with `runDurableObjectAlarm` (`cloudflare:test`). Storage is isolated per test
file, not per test, so every test creates its own token and session id. Requests that need a refusing,
recording or broken binding call the Worker's `fetch` with a hand-made `env`.

The output contains a line `kj/async-io.c++:760: disconnected: read end of pipe was aborted` with a stack. It
comes from the tests that stop reading an oversized body, and it is not a failure.

The `web` job in `.github/workflows/tests.yml` runs the same commands plus `wrangler deploy --dry-run` (which
checks the configuration and bundles the Worker without uploading anything) on every pull request; its result is
part of the required `tests` status. The job has no token and no secrets and does not write caches.

To try the relay by hand: `npx wrangler dev` serves it on `http://localhost:8787`. A local setup page needs its
origin allowed, for example `npx wrangler dev --var PAGE_ORIGINS:http://localhost:8788`.

## Deploy

There is no deploy job: the relay is deployed by hand, by the maintainer or someone they give the token to. A deploy
changes what every watch talks to, so it is done from a clean checkout of a merged commit on `main`, never from a
working copy or a pull request branch.

### Open: free-plan smoke test (S1), before the page and the app

The relay has not run on a real free account yet. Probe S1 (plan, section 9.1) must pass on the maintainer's account
before the setup page (PR 2) and the app (PR 3) build on this relay. It answers:

- Does the SQLite-backed Durable Object migration `v1` deploy on the free plan?
- Does the `ratelimits` binding deploy and limit there (the rate-limit check below gives at least one `429`)? If
  not: a substitute that costs nothing (for example a small in-memory counter per address, in `allowed()` in
  `src/index.js`), or the maintainer decides.
- Does the WebSocket with the Hibernation API connect, stay idle for a minute and still deliver? Are protocol
  pings answered?
- Does the alarm fire, and does `deleteAll()` leave no alarm behind?
- Are `preview_urls: false` and `observability.enabled: false` accepted, and is the API token below enough?

The probe uses a Worker name of its own (for example `npx wrangler deploy --name wristcards-s1`, removed with
`npx wrangler delete --name wristcards-s1`), so that it never touches the real relay. The questions about
Cloudflare Pages belong to PR 2.

### Once, before the first deploy

1. A Cloudflare account on the free plan, used for Wristcards only (the free quotas are per account), with
   two-factor login and **no payment method**. Without a payment method the account cannot cost money; when the
   daily quota is used up, requests fail until 00:00 UTC.
2. A neutral `workers.dev` subdomain (Workers & Pages → your subdomain), for example `wristcards`. The relay URL
   is then `https://<worker name>.<subdomain>.workers.dev`, by default
   `https://wristcards-setup.wristcards.workers.dev`. It appears in the app's and the page's source code and in
   the page's headers.
3. A custom API token for this account only (My Profile → API Tokens → Create Token → Create Custom Token) with
   exactly these permissions:
   - Account · Workers Scripts · Edit
   - Account · Account Settings · Read
   - User · User Details · Read
   - User · Memberships · Read

   Account Resources: include only the Wristcards account; no zone resources. Not the "Edit Cloudflare
   Workers" template: it also grants KV, R2, Workers Tail and routes on zones, none of which the relay needs. If
   wrangler reports a missing permission, add only that one. Whoever holds the token can change the relay. It
   is used only in the deploy step below, never in CI.

### Names

All account-dependent names are in `wrangler.jsonc`, and what is committed there is what gets deployed:

| Setting | Value | Notes |
|---|---|---|
| `name` | `wristcards-setup` | Worker name, part of the relay URL. **Placeholder** until the account exists. |
| `vars.PAGE_ORIGINS` | `https://wristcards-setup.pages.dev` | Space-separated exact origins of the setup page. **Placeholder** until the Pages project exists (its name is the host). Never add `*.pages.dev` aliases. |
| `vars.REQUIRE_LIMITS` | `1` | A missing rate-limit binding answers `503` (see "Limits"). |
| `ratelimits[].namespace_id` | `6901`, `6902`, `6903` | Any integers unique within the account. |

The two placeholders become final when the maintainer has created the account and the Pages project (S1 and PR 2). If a
name differs, change `wrangler.jsonc` in a pull request before the first deploy; the app and the page carry the
relay URL and the page origin as well. Never override them at deploy time with `--name` or `--var`: the next
deploy from `main` would silently put the committed values back.

A relay that moves to another URL gets a **new relay id** in the app and the page; the URL of an existing relay id
never changes (PROTOCOL.md, section 2).

### Each deploy

```sh
git clone https://github.com/mcdax/wristcards.git wristcards-deploy
cd wristcards-deploy
git checkout <merge commit on main>
git status                      # must be clean
cd relay
npm ci --ignore-scripts
npm run vectors:check && npm test
npx wrangler deploy --dry-run   # shows the bindings; check the name, PAGE_ORIGINS and REQUIRE_LIMITS
read -rs CLOUDFLARE_API_TOKEN && export CLOUDFLARE_API_TOKEN   # paste the token, nothing is echoed
npx wrangler deploy
unset CLOUDFLARE_API_TOKEN
```

If the account has more than one membership, also export `CLOUDFLARE_ACCOUNT_ID`. On a personal machine
`npx wrangler login` works instead of a token.

On the first deploy wrangler applies the Durable Object migration `v1` (a SQLite-backed class). Never edit or
remove an applied migration; a new class or a rename needs a new migration tag.

### Check after the deploy

From the `relay` directory of the same checkout:

```sh
relay=https://wristcards-setup.<subdomain>.workers.dev
page=https://wristcards-setup.pages.dev                               # the value of PAGE_ORIGINS
sid=$(head -c 16 /dev/urandom | base64 | tr '+/' '-_' | tr -d '=')   # a random, valid session id
curl -si "$relay/v1/health"                                           # 200, body "ok", Cache-Control: no-store
curl -si "$relay/v1/sessions/$sid" -H "Origin: https://evil.example"  # 403, no CORS headers
curl -si "$relay/v1/sessions/$sid" -H "Origin: $page"                 # 404 with CORS headers
curl -si "$relay/v1/sessions/$sid/watch?mode=resume"                  # 426
node tools/probe-watch.mjs "$relay"   # "ok: ready 600 …": a WebSocket like the watch's (then cancelled)
```

The rate limits: 40 status reads from one address.

```sh
for i in $(seq 40); do
  curl -s -o /dev/null -w '%{http_code}\n' "$relay/v1/sessions/$sid" -H "Origin: $page"
done | sort | uniq -c   # mostly 404, and at least one 429
```

The limiter is approximate and counts per Cloudflare location, so the first `429` need not come right after the
30th read, but at least one must come. No `429` at all: the binding does not limit (S1). `503` on every read: the
binding is missing (`REQUIRE_LIMITS`).

Then, once the app and the page exist, one setup end to end.

### Roll back or remove

- `npx wrangler deployments list` and `npx wrangler rollback <version id>` go back to an earlier version.
- `npx wrangler delete` removes the Worker and its sessions. Watches then fall back to manual sign-in.

## What it stores and logs

- Per session, for at most ten minutes (plus a late alarm): state, expiry, a connection counter, the envelope
  (only until the watch acknowledges it or the user cancels) and its SHA-256. No IP addresses, tokens or keys.
- The Worker logs nothing, and Workers Logs are switched off (`observability.enabled: false`). That does not
  switch off every log the provider keeps; see PROTOCOL.md, section 6, for what "deleted" does and does not mean.

## Limits

- Per client address (IPv6: per /64) and 60 s: 12 watch connects, 12 posts, 30 status reads (Workers Rate
  Limiting binding, approximate, per location). A limiter that fails at run time lets requests through. A missing
  binding answers `503`, since `wrangler.jsonc` sets `REQUIRE_LIMITS` to `1`; a self-hosted relay without the
  bindings leaves that variable out.
- Per POST: at most 4096 bytes, and the whole body within 10 s (`408` otherwise). The front Worker reads it before
  the session object is involved, so a slow upload never keeps an object active (objects are billed while active).
- Per session: one message of at most 4096 bytes, one socket, 600 s.
- Free plan (per account and day): 100,000 Worker requests, 100,000 Durable Object requests, 100,000 rows
  written. A completed setup costs about 4 Worker requests, 4 object requests and 8–10 written rows, so the row
  limit allows roughly 10,000 setups a day (an estimate from the documented meters, not a measurement).

Whether the rate-limit binding deploys and limits on the free plan is not documented; probe S1 (see "Deploy")
answers it.
