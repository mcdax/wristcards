# Setup page

The page behind the QR code of "Set up on phone" (issue #69). It takes the sync account, encrypts it for the watch
that showed the code and sends it through the [relay](../relay/README.md). Protocol:
[relay/PROTOCOL.md](../relay/PROTOCOL.md).

Plain HTML, CSS and JavaScript without a build step: `public/` is uploaded as it is. The page loads nothing from other
addresses, stores nothing and logs nothing. It is the one place outside the watch where the password exists in plain
text, so whoever can change it can read passwords. Hence the strict headers, the approval of every deploy and the
comparison of the live page with this repository.

## Relays

`public/config.js` maps the relay id in the QR code to an address, and `public/_headers` allows connections to
exactly these addresses; a test fails if the two differ. An id without an address (`null`) is not in use yet.

To put the main relay `a` into use, set its address in `config.js`, add it to `connect-src` in `_headers`, and set the
same address in the app's `gradle.properties`. A relay is always added here first, before a signed list or an app
version names it. An id never changes its address.

## Tests

Needs Node.js 22.19 or newer, no Cloudflare account.

```sh
npm ci --ignore-scripts --prefix ../relay
npm ci --ignore-scripts
npm test                                                  # without a browser
npx playwright install chromium webkit firefox            # once
npm run test:browser                                      # against a local relay
```

`npm test` also covers `ci/setup_send.mjs`, the deploy and verify scripts and the relay list scripts
([relay/MANIFEST.md](../relay/MANIFEST.md)). The browser tests load the files of `public/` unchanged, with their
headers; only the requests to the relay's address are answered by a local relay.

## Deploy

Actions → **Deploy setup page** → Run workflow → branch `main`. The run tests the commit, waits for the maintainer's
approval, uploads it and compares the live page with it.

Once, before the first deploy:

1. In the Cloudflare account of the relay, create a Pages project for direct upload with the name `wristcards-setup`
   and the production branch `main`: `npx wrangler pages project create wristcards-setup --production-branch main`.
   Its address must be exactly `https://wristcards-setup.pages.dev`. If the name is taken and Cloudflare assigns
   another address, stop: the address is part of the app, the relay's `PAGE_ORIGINS`, `package.json` and `deploy.sh`.
2. Leave Web Analytics off for the project: it would add a script to the page.
3. The token of the GitHub environment `production` ([relay/README.md](../relay/README.md#once-before-the-first-deploy))
   also needs Account · Cloudflare Pages · Edit.
4. After the first deploy, set the repository variable `SETUP_PAGE_LIVE` to `true`. The workflow "Verify setup page"
   then compares the live page with the repository every week.

By hand, only if GitHub Actions is not available, from a clean checkout of a commit on `main`: `npm ci
--ignore-scripts`, the tests, then `./deploy.sh` with `CLOUDFLARE_API_TOKEN` and `CLOUDFLARE_ACCOUNT_ID` set for this
command only, then `../ci/setup_page_verify.sh`.

## Verify

`ci/setup_page_verify.sh` reads the commit from the live page's `version.txt`, checks that it is on `main`, and compares
every file and header with that commit. Anyone can run it from a clone. It sees what the page serves to the computer it
runs on, and it cannot find additional files.

## Roll back

Revert the change on `main` and deploy again. If that takes too long, the Cloudflare dashboard can switch back to an
earlier deployment (Pages project → Deployments → Rollback); its `version.txt` still names the right commit.
