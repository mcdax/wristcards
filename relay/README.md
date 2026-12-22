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
| `wrangler.jsonc` | Worker configuration: name, address, Durable Object, rate limits, allowed page origins. No account id, no secrets. |
| `test/*.test.js` | Tests; they run inside `workerd`, the Workers runtime (see below). |
| `vectors-v1.txt` | Test vectors shared with the setup page and the app ([PROTOCOL.md](PROTOCOL.md#10-test-vectors)). |
| `tools/make-vectors.mjs` | Generates and checks `vectors-v1.txt` (test-only crypto in both directions). |
| `tools/probe-watch.mjs` | Post-deploy check: connects to a relay like a watch and expects `ready <n>`. |
| `tools/sign-relays.sh`, `tools/verify-relays.sh` | Sign and check the list of relays ([MANIFEST.md](MANIFEST.md)). |
| `selfhost/` | The same relay as a container, without Cloudflare: [selfhost/README.md](selfhost/README.md). |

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
checks the configuration and bundles the Worker without uploading anything) and the image build and smoke test of
the self-hosted relay on every pull request; its result is part of the required `tests` status. The job has no token and no secrets and does not write caches.

To try the relay by hand: `npx wrangler dev` serves it on `http://localhost:8787`. A local setup page needs its
origin allowed, for example `npx wrangler dev --var PAGE_ORIGINS:http://localhost:8788`.

## Deploy

A deploy changes what every watch talks to, so it only ever deploys a merged commit on `main`, never a working copy
or a pull request branch. The usual way is the workflow `.github/workflows/deploy-relay.yml` ("Deploy relay"): it
runs only when started by hand on `main`, tests the commit, waits for the maintainer's approval, deploys and then
runs the checks below against the deployed relay. The Cloudflare token is a secret of the GitHub environment
`production` and reaches only the deploy step; no pull request job ever sees it (the `web` job in `tests.yml` has no
token). Deploying from a local checkout stays possible as a fallback (see "Manual deploy").

### Open: first run on the free plan (S1), before the page and the app use it

The relay has not run on a real free account yet. The first deploy answers these questions. Nothing talks to
the relay before the setup page and the app name its address, so that deploy can fail without harm:

- Does the SQLite-backed Durable Object migration `v1` deploy on the free plan?
- Does the `ratelimits` binding deploy and limit there (the rate-limit check below gives at least one `429`)? If
  not: a substitute that costs nothing (for example a small in-memory counter per address, in `allowed()` in
  `src/index.js`), or the maintainer decides.
- Does the WebSocket with the Hibernation API connect, stay idle for a minute and still deliver? Are protocol
  pings answered?
- Does the alarm fire, and does `deleteAll()` leave no alarm behind?
- Are the custom domain, `preview_urls: false` and `observability.enabled: false` accepted, and is the API token
  below enough?

The deploy workflow checks the routes, the WebSocket and the rate limit; the idle connection and the alarm are
checked by hand. Do not deploy a trial copy with `--name`: it would take over the custom domain.

### Once, before the first deploy

1. The Cloudflare account that manages the zone `mcdax.de`, with two-factor login and on the **Workers Free** plan.
   On that plan requests beyond the daily quota fail until 00:00 UTC, they do not cost anything. The quota is per
   account and shared with every other Worker in it.
2. Open Workers & Pages in the dashboard once, which sets up Workers for the account. The relay URL is
   `https://relay01.wristcards.mcdax.de`, a custom domain of the Worker. The first deploy creates its DNS record
   and certificate; do not create a record for it by hand (an existing `CNAME` makes the deploy fail).
3. A custom API token (My Profile → API Tokens → Create Token → Create Custom Token) with exactly these
   permissions:
   - Account · Workers · Admin for the first deploy, which creates the Worker; after it Editor is enough
   - Account · Account Settings · Read
   - Zone · Workers Routes · Edit (for the custom domain)
   - User · User Details · Read
   - User · Memberships · Read
   - Account · Cloudflare Pages · Edit, for the setup page ([setup-page/README.md](../setup-page/README.md#deploy))

   Account Resources: include only this account. Zone Resources: include only the specific zone `mcdax.de`. Not the
   "Edit Cloudflare Workers" template: it also grants KV, R2 and Workers Tail, none of which the relay needs, and
   never the account's global API key. If wrangler reports a missing permission, add only that one. Whoever holds
   the token can change every Worker in the account and the Worker routes of the zone. It is used only in the deploy
   step, never in a pull request job.
4. On GitHub, Settings → Environments → New environment `production`:
   - Deployment protection rules: **Required reviewers** = the maintainer. Leave "Prevent self-review" off when
     the maintainer is the only reviewer, otherwise nobody can approve a run they started themselves.
   - Deployment branches and tags: **Selected branches and tags**, only `main`.
   - Environment secrets: `CLOUDFLARE_API_TOKEN` (the token from step 3) and `CLOUDFLARE_ACCOUNT_ID` (Workers &
     Pages → Account ID in the sidebar). Environment secrets, not repository secrets: only jobs of this
     environment can read them, and only after the approval.
5. Settings → Secrets and variables → Actions → Variables → New repository variable `RELAY_URL` =
   `https://relay01.wristcards.mcdax.de` (no path). The checks after the deploy use it. Until it exists, enter the
   URL in the run form (field "Relay URL"); a run without either stops before asking for approval.

### Names

All names are in `wrangler.jsonc`, and what is committed there is what gets deployed:

| Setting | Value | Notes |
|---|---|---|
| `name` | `wristcards-setup` | Worker name, only visible in the account. A new name would be a second Worker. |
| `routes[].pattern` | `relay01.wristcards.mcdax.de` | The relay URL's host, a custom domain. `workers_dev` is `false`, so there is no other address. |
| `vars.PAGE_ORIGINS` | `https://setup.wristcards.mcdax.de` | Space-separated exact origins of the setup page. Never add previews or other copies of the page. |
| `vars.REQUIRE_LIMITS` | `1` | A missing rate-limit binding answers `503` (see "Limits"). |
| `ratelimits[].namespace_id` | `6901`, `6902`, `6903` | Any integers unique within the account. |

The app and the page carry the relay URL as well. Never override the names at deploy time with `--name` or `--var`:
the next deploy from `main` would silently put the committed values back.

A relay that moves to another URL gets a **new relay id** in the app and the page; the URL of an existing relay id
never changes (PROTOCOL.md, section 2).

### Each deploy

Actions → **Deploy relay** → Run workflow → branch `main` → Run workflow. The run deploys the commit that was the tip
of `main` when it was started:

1. Job `test` (no environment, no secrets): test vectors, relay tests and `wrangler deploy --dry-run`. A run that
   was not started on `main`, or that has no relay URL, stops here.
2. Job `deploy` waits for approval: the maintainer opens the run, checks the commit and approves ("Review
   deployments" → `production` → Approve and deploy).
3. It installs again from the lockfile (without the token), shows the bindings (dry run) and runs
   `npx wrangler deploy`, the only step with `CLOUDFLARE_API_TOKEN` and `CLOUDFLARE_ACCOUNT_ID` in its environment.
4. Then the checks from "Check after the deploy" against the relay URL: routes and CORS, the WebSocket probe and the
   rate limit. If one fails, the run fails; the deploy stays in place (see "Roll back or remove"). The run summary
   shows the deployed commit and the Cloudflare version id.

Deploys never run side by side (one concurrency group, never cancelled). Who may start the workflow does not
matter: nothing is deployed without the approval.

On the first deploy wrangler applies the Durable Object migration `v1` (a SQLite-backed class). Never edit or
remove an applied migration; a new class or a rename needs a new migration tag.

A self-hosted relay is not part of this workflow. When `src/` changes, build its image again from the merged commit
([selfhost/README.md](selfhost/README.md)).

### Manual deploy

Fallback when GitHub Actions is not available, by the maintainer or someone they give a token to. Always from a
clean checkout of a merged commit on `main`:

```sh
git clone https://github.com/mcdax/wristcards.git wristcards-deploy
cd wristcards-deploy
git checkout <merge commit on main>
git status                      # must be clean
cd relay
npm ci --ignore-scripts
npm run vectors:check && npm test
npx wrangler deploy --dry-run   # shows the bindings; check PAGE_ORIGINS and REQUIRE_LIMITS
read -rs CLOUDFLARE_API_TOKEN && export CLOUDFLARE_API_TOKEN   # paste the token, nothing is echoed
npx wrangler deploy
unset CLOUDFLARE_API_TOKEN
```

If the account has more than one membership, also export `CLOUDFLARE_ACCOUNT_ID`. On a personal machine
`npx wrangler login` works instead of a token. Then run the checks below by hand.

### Check after the deploy

The deploy workflow runs these checks itself. By hand, from the `relay` directory of the same checkout:

```sh
relay=https://relay01.wristcards.mcdax.de
page=https://setup.wristcards.mcdax.de                                # the value of PAGE_ORIGINS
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
- `npx wrangler delete` removes the Worker and its sessions. Check afterwards that the DNS record of `relay01` is
  gone too. Watches then use the fallback relay or manual sign-in.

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

Whether the rate-limit binding deploys and limits on the free plan is not documented; the first deploy (S1, see
"Deploy") answers it.
