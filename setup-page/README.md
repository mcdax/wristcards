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

The page is served by Cloudflare Pages at `https://setup.wristcards.mcdax.de`. Actions → **Deploy setup page** → Run
workflow → branch `main`. The run tests the commit, waits for the maintainer's approval, uploads it and compares the
live page with it.

Once, before the first deploy:

1. In the Cloudflare account of the relay, create a Pages project for direct upload with the name `wristcards-setup`
   and the production branch `main`: `npx wrangler pages project create wristcards-setup --production-branch main`.
   If the name is taken, choose another one here and in `deploy.sh`.
2. Leave Web Analytics off for the project: it would add a script to the page.
3. In the project, under Custom domains, add `setup.wristcards.mcdax.de`. Then, and not before, point the domain's
   `CNAME` record to the project's `pages.dev` address. The domain does not have to be managed by Cloudflare.
4. The token of the GitHub environment `production` ([relay/README.md](../relay/README.md#once-before-the-first-deploy))
   also needs Account · Cloudflare Pages · Edit.
5. After the first deploy, set the repository variable `SETUP_PAGE_LIVE` to `true`. The workflow "Verify setup page"
   then compares the live page with the repository every week.

The address is part of the app, the relay's `PAGE_ORIGINS` and `package.json`. It cannot change for app versions that
are already installed. The project's `pages.dev` address shows the same page, but the relay does not accept it.

By hand, only if GitHub Actions is not available, from a clean checkout of a commit on `main`: `npm ci
--ignore-scripts`, the tests, then `./deploy.sh` with `CLOUDFLARE_API_TOKEN` and `CLOUDFLARE_ACCOUNT_ID` set for this
command only, then `../ci/setup_page_verify.sh`.

## Standby

The same page as a container ([Dockerfile](Dockerfile)), for the case that Cloudflare Pages is not available: nginx
with the files of `public/`, the headers of `public/_headers` and `version.txt`, which names the commit. It is built
directly from a commit on `main`:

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
- To update, set both places to the new commit and build again. Keep it at the commit that Pages serves.
- To switch over, point the DNS record of the page's address to the standby, and back afterwards. Cloudflare deactivates
  the custom domain in the meantime, so the way back can cause errors until it is active again. Not for short outages.

`test/container.sh` builds the image and checks files, headers and types; the `web` job runs it on every pull request.

## Verify

`ci/setup_page_verify.sh` reads the commit from the live page's `version.txt`, checks that it is on `main`, and compares
every file and header with that commit. Anyone can run it from a clone. It sees what the page serves to the computer it
runs on, and it cannot find additional files.

## Roll back

Revert the change on `main` and deploy again. If that takes too long, the Cloudflare dashboard can switch back to an
earlier deployment (Pages project → Deployments → Rollback); its `version.txt` still names the right commit.
