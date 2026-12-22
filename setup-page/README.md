# Setup page

The page behind the QR code of "Set up on phone" (issue #69). It takes the sync account, encrypts it for the watch
that showed the code and sends it through the [relay](../relay/README.md). Protocol:
[relay/PROTOCOL.md](../relay/PROTOCOL.md).

Plain HTML, CSS and JavaScript without a build step: `public/` is served as it is. The page loads nothing from other
addresses, stores nothing and logs nothing. It is the one place outside the watch where the password exists in plain
text, so whoever can change it can read passwords. Hence the strict headers, the container pinned to a commit and the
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

`npm test` also covers `ci/setup_send.mjs`, the verify script and the relay list scripts
([relay/MANIFEST.md](../relay/MANIFEST.md)). The browser tests load the files of `public/` unchanged, with their
headers; only the requests to the relay's address are answered by a local relay.

## Deploy

The page is a container ([Dockerfile](Dockerfile)): nginx with the files of `public/`, the headers of
`public/_headers` and `version.txt`, which names the commit. It is built directly from a commit on `main`:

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
- The address is part of the app, the relay's `PAGE_ORIGINS` and `package.json`. It cannot change for app versions that
  are already installed.
- To update, set both places to the new commit, build again, and run `ci/setup_page_verify.sh`.
- After the first deploy, set the repository variable `SETUP_PAGE_LIVE` to `true`. The workflow "Verify setup page"
  then compares the live page with the repository every week.

`test/container.sh` builds the image and checks files, headers and types; the `web` job runs it on every pull request.

## Verify

`ci/setup_page_verify.sh` reads the commit from the live page's `version.txt`, checks that it is on `main`, and compares
every file and header with that commit. Anyone can run it from a clone. It sees what the page serves to the computer it
runs on, and it cannot find additional files.

## Roll back

Set the commit back to the earlier one and build again, or revert the change on `main` and deploy that.
