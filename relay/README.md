# Setup relay

The relay for "Set up on phone" (issue #69): a Cloudflare Worker with one Durable Object per setup session. It
passes exactly one end-to-end encrypted message from the setup page on the phone to the watch and forgets it
again. It never sees the key, so it cannot read what it passes on.

The protocol is specified in [PROTOCOL.md](PROTOCOL.md); this file covers the code, the tests and the deployment.

## Files

| File | Purpose |
|---|---|
| `src/index.js` | Front Worker: routing, validation, CORS, rate limits, token check. Passes a new internal request without the token to the session object. |
| `src/session.js` | Durable Object `SetupSession`: session state, the WebSocket to the watch (Hibernation API), expiry alarm. |
| `src/protocol.js` | Constants and pure helpers: canonical base64url, `sidForToken`, limits, close codes. |
| `wrangler.jsonc` | Worker configuration: name, Durable Object, rate limits, allowed page origins. No account id, no secrets. |
| `test/*.test.js` | Tests; they run inside `workerd`, the Workers runtime (see below). |
| `vectors-v1.txt` | Test vectors shared with the setup page and the app ([PROTOCOL.md](PROTOCOL.md#10-test-vectors)). |
| `tools/make-vectors.mjs` | Generates and checks `vectors-v1.txt` (test-only crypto in both directions). |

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

The `web` job in `.github/workflows/tests.yml` runs the same commands plus `wrangler deploy --dry-run` (which
checks the configuration and bundles the Worker without uploading anything) on every pull request; its result is
part of the required `tests` status. The job has no token and no secrets and does not write caches.

To try the relay by hand: `npx wrangler dev` serves it on `http://localhost:8787`. A local setup page needs its
origin allowed, for example `npx wrangler dev --var PAGE_ORIGINS:http://localhost:8788`.

## Deploy

There is no deploy job: the relay is deployed by hand, by the maintainer or someone they give the token to. A deploy
changes what every watch talks to, so it is done from a clean checkout of a merged commit on `main`, never from a
working copy or a pull request branch.

### Once, before the first deploy

1. A Cloudflare account on the free plan, used for Wristcards only (the free quotas are per account), with
   two-factor login and **no payment method**. Without a payment method the account cannot cost money; when the
   daily quota is used up, requests fail until 00:00 UTC.
2. A neutral `workers.dev` subdomain (Workers & Pages → your subdomain), for example `wristcards`. The relay URL
   is then `https://<worker name>.<subdomain>.workers.dev`, by default
   `https://wristcards-setup.wristcards.workers.dev`. It appears in the app's and the page's source code and in
   the page's headers.
3. An API token for this account only (My Profile → API Tokens → Create Token → "Edit Cloudflare Workers"
   template, restricted to this account). Whoever holds it can change the relay. It is used only in the deploy
   step below, never in CI.

### Names

All account-dependent names are in `wrangler.jsonc`:

| Setting | Default | Notes |
|---|---|---|
| `name` | `wristcards-setup` | Worker name, part of the relay URL. |
| `vars.PAGE_ORIGINS` | `https://wristcards-setup.pages.dev` | Space-separated exact origins of the setup page. Must match the page's real origin once the Pages project exists. Never add `*.pages.dev` aliases. |
| `ratelimits[].namespace_id` | `6901`, `6902`, `6903` | Any integers unique within the account. |

To deploy under other names without editing the file:
`npx wrangler deploy --name <worker name> --var PAGE_ORIGINS:"https://<page origin>"`.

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
npx wrangler deploy --dry-run   # shows the bindings; check the name and PAGE_ORIGINS
read -rs CLOUDFLARE_API_TOKEN && export CLOUDFLARE_API_TOKEN   # paste the token, nothing is echoed
npx wrangler deploy
unset CLOUDFLARE_API_TOKEN
```

If the account has more than one membership, also export `CLOUDFLARE_ACCOUNT_ID`. On a personal machine
`npx wrangler login` works instead of a token.

On the first deploy wrangler applies the Durable Object migration `v1` (a SQLite-backed class). Never edit or
remove an applied migration; a new class or a rename needs a new migration tag.

### Check after the deploy

```sh
relay=https://wristcards-setup.<subdomain>.workers.dev
sid=AAAAAAAAAAAAAAAAAAAAAA   # a valid, unused session id
curl -si "$relay/v1/health"                                    # 200, body "ok", Cache-Control: no-store
curl -si "$relay/v1/sessions/$sid" -H "Origin: https://evil.example"                 # 403, no CORS headers
curl -si "$relay/v1/sessions/$sid" -H "Origin: https://wristcards-setup.pages.dev"   # 404 with CORS headers
curl -si "$relay/v1/sessions/$sid/watch?mode=resume"           # 426
```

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

- Per client address and 60 s: 12 watch connects, 12 posts, 30 status reads (Workers Rate Limiting binding,
  approximate, per location). A missing or failing limiter lets requests through.
- Per session: one message of at most 4096 bytes, one socket, 600 s.
- Free plan (per account and day): 100,000 Worker requests, 100,000 Durable Object requests, 100,000 rows
  written. A completed setup costs about 4 Worker requests, 4 object requests and 8–10 written rows, so the row
  limit allows roughly 10,000 setups a day (an estimate from the documented meters, not a measurement).

Not verified yet on a real free account: that the rate-limit binding deploys and limits there (the documentation
does not say). If it does not, `allowed()` in `src/index.js` is the one place to put a substitute.
