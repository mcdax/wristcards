# Setup page

The page behind the QR code of "Set up on phone" (issue #69). It takes the sync account, encrypts it for the watch
that showed the code and sends it through the [relay](../relay/README.md). Protocol:
[relay/PROTOCOL.md](../relay/PROTOCOL.md).

Plain HTML, CSS and JavaScript: `public/` is uploaded as it is, without a build step. The page loads nothing from other
addresses, stores nothing and logs nothing. It is the one place outside the watch where the password exists in plain
text, so whoever can change it can read passwords. Hence the strict headers, the approval of every deploy and the
comparison of the live page with this repository.

## Relays

`public/config.js` maps the relay id in the QR code to an address, and `public/_headers` allows connections to
exactly these addresses; a test fails if the two differ. An id without an address (`null`) is not in use yet.

`a` is the main relay at Cloudflare (`relay/wrangler.jsonc`), `b` the self-hosted fallback. The app names `a` only
after the relay is deployed and checked. A relay is always added here first, before a signed list or an app version
names it. An id never changes its address.

## On the same Wi-Fi

The watch can serve the page itself ([PROTOCOL.md](../relay/PROTOCOL.md#9-on-the-same-wi-fi)). The app contains the files
of `public/`, unchanged, except for `config.js`: the one in `watch/` names the watch as the relay and loads
`subtle.js`, the part of WebCrypto that browsers leave out over plain HTTP. `gcm.js` is the AES-GCM for it, bundled
from [@noble/ciphers](https://github.com/paulmillr/noble-ciphers) (MIT) with `npm run build`; a test fails if it is not
what the build makes. Nothing in `watch/` is ever uploaded.

## Tests

Needs Node.js 22.19 or newer, no Cloudflare account.

```sh
npm ci --ignore-scripts --prefix ../relay
npm ci --ignore-scripts
npm test                                                  # without a browser
npx playwright install chromium webkit firefox            # once
npm run test:browser                                      # against a local relay
```

`npm test` also covers `ci/setup_send.mjs`, the deploy and verify scripts and the scripts for the signed list
([relay/MANIFEST.md](../relay/MANIFEST.md)). The browser tests load the files of `public/` unchanged, with their
headers; only the requests to the relay's address are answered by a local relay.

## Deploy

Cloudflare serves the page at `https://setup.wristcards.mcdax.de`, as static files without any code of ours
([wrangler.jsonc](wrangler.jsonc)). Actions → **Deploy setup page** → Run workflow → branch `main`. The run tests the
commit, waits for the maintainer's approval, uploads it and compares the live page with it.

The account, the zone and the token of the GitHub environment `production` are the relay's
([relay/README.md](../relay/README.md#once-before-the-first-deploy)). The first deploy creates the DNS record and the
certificate, and replaces an existing record of that name. Afterwards set the repository variable `SETUP_PAGE_LIVE` to
`true`: the workflow "Verify setup page" then compares the live page and its fallback with the repository every week.
Leave Web Analytics and everything else that changes pages off for the zone.

The address is part of the app, the relays' `PAGE_ORIGINS` and `package.json`. It cannot change for app versions that
are already installed.

By hand, only if GitHub Actions is not available, from a clean checkout of a commit on `main`: `npm ci
--ignore-scripts`, the tests, then `./deploy.sh` with `CLOUDFLARE_API_TOKEN` and `CLOUDFLARE_ACCOUNT_ID` set for this
command only, then `../ci/setup_page_verify.sh`.

## Fallback

The same page on the maintainer's server, `https://setup2.wristcards.mcdax.de`. Before the watch shows its code, it asks
`https://setup.wristcards.mcdax.de/version.txt`. If that does not answer with a commit, the code leads to another page
that does: one of the signed list ([relay/MANIFEST.md](../relay/MANIFEST.md)), or this one, which is also built in.
If none answers, the code leads to the main page.

It is a container ([Dockerfile](Dockerfile)): nginx with the files of `public/`, the headers of `public/_headers` and
`version.txt`, which names the commit. It is built directly from a commit on `main`:

```yaml
services:
  setup-page:
    build:
      context: https://github.com/mcdax/wristcards.git#<commit>:setup-page
      args:
        COMMIT: <commit>
    restart: unless-stopped
    read_only: true
    tmpfs: [/tmp]
    cap_drop: [ALL]
    security_opt: ["no-new-privileges:true"]
    mem_limit: 64m
```

- It listens on port 8080 (plain HTTP) as user 101. A reverse proxy terminates TLS for the page's address.
- The proxy must not add, change or repeat any of the headers, must not insert anything into the page, and should not
  keep an access log.
- To update, set both places to the new commit and build again. Keep it at the commit that Cloudflare serves.

`test/container.sh` builds the image and checks files, headers and types; the `web` job runs it on every pull request.

## Verify

`ci/setup_page_verify.sh` reads the commit from the live page's `version.txt`, checks that it is on `main`, and compares
every file and header with that commit. Anyone can run it from a clone. It sees what the page serves to the computer it
runs on, and it cannot find additional files.

## Roll back

Revert the change on `main` and deploy again. If that takes too long, the Cloudflare dashboard can switch back to an
earlier version (Workers & Pages → `wristcards-setup-page` → Deployments → Rollback); its `version.txt` still
names the right commit.
