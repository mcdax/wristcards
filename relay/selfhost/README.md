# Self-hosted relay

The relay from [`../src`](../src), unchanged, as a container: it runs on
[workerd](https://github.com/cloudflare/workerd), the open-source runtime behind Cloudflare Workers, and needs no
Cloudflare account. It is meant for a fallback relay behind a reverse proxy that terminates TLS.

| File | Purpose |
|---|---|
| `config.capnp` | workerd configuration, the counterpart of `../wrangler.jsonc` |
| `Dockerfile` | The image. workerd comes from `../package-lock.json`, so it is the version the relay tests run in. |
| `start.sh` | Entry point: starts workerd and removes the empty database files it leaves behind |
| `smoke.mjs` | Smoke test against a running relay |

## Build and run

The build context is `relay/`, not this directory. From a checkout, or directly from a commit:

```sh
docker build -f selfhost/Dockerfile -t wristcards-relay relay/
docker build -f selfhost/Dockerfile -t wristcards-relay "https://github.com/mcdax/wristcards.git#<commit>:relay"
```

```yaml
services:
  relay:
    image: wristcards-relay
    restart: unless-stopped
    init: true
    read_only: true
    tmpfs:
      - /sessions:size=64m,mode=0700,uid=65532,gid=65532
    cap_drop: [ALL]
    security_opt: ["no-new-privileges:true"]
    mem_limit: 512m
```

- It listens on port 8080 (plain HTTP) as user 65532. Do not publish the port; only the proxy should reach it.
- **`/sessions` must be a tmpfs.** Sessions live there, in memory only, and a restart drops them. Without the mount
  the relay does not start. (workerd's own in-memory storage has no SQLite, which the relay needs.)
- `init: true` lets the container stop at once. Without it workerd is process 1 and ignores the stop signal, and
  Docker kills it after 10 seconds.
- `PAGE_ORIGINS`: space-separated exact origins of the setup page. Default: the value in `../wrangler.jsonc`.
- The health check asks `/v1/health`.

## The reverse proxy

**The relay itself has no rate limits here**: the bindings it uses for them exist only at Cloudflare. The proxy has
to limit, per client address and in total. Every request for a session id, even an unknown one, keeps an object of
about 250 KB in memory for some 10 seconds, so a flood without a total limit ends at the memory limit.

For nginx:

```nginx
# http level. The numbers per address are those of the Cloudflare relay (../README.md, "Limits").
limit_req_zone $binary_remote_addr zone=relay_ip:1m rate=30r/m;
limit_req_zone $server_name zone=relay_all:1m rate=20r/s;
limit_conn_zone $binary_remote_addr zone=relay_conn:1m;
map $http_upgrade $relay_connection { default upgrade; "" ""; }

# in the server block of the relay's host name
access_log off;
client_max_body_size 8k;
location / {
    limit_req zone=relay_ip burst=40 nodelay;
    limit_req zone=relay_all burst=40 nodelay;
    limit_req_status 429;
    limit_conn relay_conn 10;
    limit_conn_status 429;
    proxy_pass http://relay:8080;
    proxy_http_version 1.1;
    proxy_set_header Host $host;
    proxy_set_header Upgrade $http_upgrade;
    proxy_set_header Connection $relay_connection;
    proxy_read_timeout 660s;
    proxy_send_timeout 660s;
}
```

- WebSocket upgrade: HTTP/1.1 to the relay, with the `Upgrade` and `Connection` headers. The `Authorization` and
  `Origin` headers must arrive unchanged, and the proxy must not add CORS headers of its own.
- The read timeout must be above 600 s: an idle WebSocket stays open for the whole life of a session.
- The body limit must be above 4096 bytes, the size of a message; the relay refuses anything larger itself.
- An answer from the proxy itself (a `429`, for example) has no CORS headers, so the page sees a network error
  and not the status.
- The relay logs no requests. Whether addresses are logged is up to the proxy.

## Smoke test

Needs only Node.js 22.19 or newer, no `npm ci`. From `relay/`:

```sh
node selfhost/smoke.mjs http://127.0.0.1:8080              # a few seconds
node selfhost/smoke.mjs http://127.0.0.1:8080 --idle 12    # sessions survive the eviction of their object
node selfhost/smoke.mjs http://127.0.0.1:8080 --expiry     # slow, 10 minutes: an idle socket until the expiry
```

It makes some 25 requests in one go from one address, which the limits above let through once a minute or so; a
stricter proxy answers some with `429`, and checks fail.
The `web` job in `.github/workflows/tests.yml` builds the image and runs the test on every pull request, the expiry
with a copy of `protocol.js` that has a shorter `SESSION_SECONDS`.
