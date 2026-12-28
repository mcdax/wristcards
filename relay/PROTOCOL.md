# Phone setup protocol, version 1

Normative description of how the watch, the setup page and a relay exchange one sign-in for "Set up on phone"
(issue #69). The watch app, the page and the relay are tested against this file and share one vectors file,
[`vectors-v1.txt`](vectors-v1.txt).

In short: the watch shows a QR code with a link to the setup page. The link's fragment carries a session id and
a key. The page encrypts the sync account with that key and posts the ciphertext to a relay. The watch holds a
WebSocket to the relay, receives the ciphertext, decrypts it, asks "Sign in?" and then signs in as usual. The relay
only ever sees ciphertext; the key never reaches it.

## 1. Parties and secrets

| Name | Size | Created by | Known to | Lifetime |
|---|---|---|---|---|
| `token` (read token) | 32 random bytes | watch (`SecureRandom`) | watch; the relay's front Worker sees it on connect (TLS), checks it, does not pass it on and does not store it | one session, memory only |
| `sid` (session id) | 16 bytes | derived: first 16 bytes of `SHA-256("wristcards-setup-sid-v1" ‖ token)` | watch, QR code, page, relay | one session |
| `key` | 32 random bytes (AES-256) | watch (`SecureRandom`) | watch, QR code, page. **Never** sent to a relay | one session, memory only |
| `rid` (relay id) | 1–4 characters `[a-z0-9]` | fixed per relay, never reused for another URL | watch, QR code, page | permanent |

`"wristcards-setup-sid-v1"` is hashed as its 23 ASCII bytes, followed by the 32 raw token bytes (not their text
form).

Text form of `token`, `sid` and `key`: base64url without padding (`sid` 22 characters, `key` and `token` 43).
**Canonical form only**: a parser checks the exact length and the alphabet, decodes, encodes again and compares
with the input. The last character of a 22- or 43-character string has unused bits; a spelling with any of them
set is refused, so one session never has two spellings.

`sid` is derived from `token` so that a relay can check "this caller may open or read session `sid`" without
storing a secret. Whoever knows only `sid` and `key` (a photo of the QR code, the page, the browser history)
cannot read the session.

A watch that tries several relays uses a fresh `token`, `sid` and `key` for every relay, so no relay ever holds a
token that is valid at another relay.

## 2. Setup URL (QR content)

```
https://<page origin>/#r=<rid>&id=<sid>&key=<key>
```

- With the page origin `https://setup.wristcards.mcdax.de` and a one-character relay id the URL has 112 bytes;
  with `https://setup2.wristcards.mcdax.de` and a four-character relay id 116. Up to 134 bytes fit the same QR code.
- The watch checks before it shows the code that the page answers: `GET /version.txt` must return the commit the page
  was made from (40 hex digits). If not, it takes another page (MANIFEST.md); if none answers, the first one.
- Relay ids are neutral (`a`, `b`, …); the URL names no provider.
- Fragment grammar (page side, strict): `#`, then `&`-separated `name=value` pairs. Required: `r`
  (`^[a-z0-9]{1,4}$`), `id` (22 characters, canonical) and `key` (43 characters, canonical). Optional: `v`
  (absent means 1; any other value means "update", no best effort). Unknown names are ignored (room for later
  additions, section 10). A name that occurs twice makes the fragment invalid.
- The page maps `r` to a relay URL from its own compiled table and never takes a URL from the fragment. An unknown
  `r` means "update".
- Browsers never send the fragment to a server. The page removes it from the address bar as its first action.

## 3. Plaintext (payload)

Binary:

```
u8      version = 1
u16be   server length    S (0..2048), then S bytes UTF-8   (empty = AnkiWeb)
u16be   user length      U (1..256),  then U bytes UTF-8
u16be   password length  P (1..1024), then P bytes UTF-8
zero bytes up to exactly 4067 bytes
```

- **One fixed size**: the payload always has 4067 bytes, the envelope always 4096. Neither the relay nor the
  network learn anything about the lengths of server, user or password. The largest content is 3335 bytes.
- The page sends `server` and `user` trimmed and `password` unchanged; it does not interpret the server URL. The
  watch applies its own address policy before it signs in.
- Parser (watch): total length exactly 4067; version exactly 1 (otherwise `Unsupported`); lengths within the
  limits; strict UTF-8 (malformed input is an error, never replaced); every padding byte zero; no control (`Cc`)
  or format (`Cf`) characters in `server` and `user`. Anything else is `Invalid`.

## 4. Envelope

```
u8          version = 1
12 bytes    nonce (random)
4083 bytes  AES-256-GCM ciphertext of the payload (4067 bytes), followed by the 16-byte tag
```

- Always 4096 bytes. Additional authenticated data: the ASCII bytes of `wristcards-setup/v1|<sid>`, with `sid`
  as its 22-character text.
- **A fresh random nonce for every encryption.** Several tabs or phones can open the same QR code and encrypt
  different plaintexts under the same key; a counter or a fixed nonce would be fatal there.
- **A retry sends the identical bytes.** The page seals once per press of "Send to watch", keeps the sealed bytes
  and posts exactly those again after a lost answer. It never encrypts the same form a second time for a retry.
- Page: WebCrypto `AES-GCM`, `tagLength: 128`, key imported as non-extractable with usage `encrypt` only; the page
  has no decrypt path. Watch: `AES/GCM/NoPadding`, `GCMParameterSpec(128, nonce)`, `updateAAD`; the app's main
  sources have no encrypt path (the sealing helper for the vectors lives in test sources).
- Only version 1 is accepted. An envelope or payload with another version byte is `Unsupported`, never "tried
  anyway".
- Result on the watch: `Ok(credentials)`, `Unsupported` ("update the app") or `Invalid` (wrong size, tag mismatch,
  bad payload). A wrong key and a tampered ciphertext cannot be told apart and get the same message.

## 5. Relay API

Base URL: the URL of the chosen relay. All paths start with `/v1`. A `<sid>` that is not 22 canonical base64url
characters gives `404` without touching any session. Every answer carries `Cache-Control: no-store` and
`X-Content-Type-Options: nosniff` (except `101`, which is the WebSocket itself).

### 5.1 `GET /v1/sessions/<sid>/watch?mode=create|resume` (watch, WebSocket upgrade)

Request headers: `Upgrade: websocket`, `Authorization: Bearer <token>`. No `Origin` header.

| Situation | `mode=create` | `mode=resume` |
|---|---|---|
| no session | create it (expiry = now + 600 s) and attach | `404`; a resume never creates a session |
| session open or submitted | attach; the expiry does not change | attach |
| session closed (delivered or cancelled) | `410` | `410` |

Checked in this order, before any session is touched: wrong method `405`; `mode` missing or unknown `400`; no
WebSocket upgrade `426` (with `Upgrade: websocket`); an `Origin` header present `403` (browsers always send one on
a WebSocket, the watch never does); token missing, malformed, not canonical or not matching `sid` `403`; rate
limited `429` with `Retry-After`.

When the platform itself refuses (for example Cloudflare's daily quota, Error 1027) the answer is not one of
ours. The watch treats **every answer other than `101`** as "this relay failed" and does not follow redirects.

After `101` the relay sends the text frame `ready <n>` (`n` = whole seconds until the expiry, 1..600). If an
envelope is stored, it follows right away as one binary frame.

A newer socket for the same session replaces the older one, which is closed with `4001`. Frames that still
arrive on a replaced socket change nothing; that socket is closed with `4001`.

### 5.2 `POST /v1/sessions/<sid>/message` (page)

Headers: `Origin: <page origin>`, `Content-Type: application/octet-stream` (parameters are ignored). Body: the
envelope.

The relay checks the origin (`403`), the content type (`415`), a `Content-Length` header if present (larger than
4096 or not a number: `413`) and the rate limit (`429`). The body is then read with a hard cap of 4096 bytes:
reading stops as soon as more arrive (`413`). The whole body must arrive within 10 s (`408` otherwise). Only then
is the session looked at. `Content-Length` is never trusted alone, and its absence is not an error. The relay does
not look inside the body; it does not check the envelope's size or version.

| Answer | Meaning |
|---|---|
| `200 {"pushed":true}` | stored and written to the connected watch socket |
| `202 {"pushed":false}` | stored; no watch socket right now (sent when the watch resumes) |
| `200`/`202` again | the **identical bytes** again (a retry), also after the watch has acknowledged them |
| `409` | a *different* message was already submitted for this session (the first one wins) |
| `410` | the session was cancelled on the watch |
| `404` | no such session (never opened, or past its expiry) |
| `400` | empty body |
| `408` | the body did not arrive within 10 s; nothing was stored (a retry sends the identical bytes) |
| `413` | more than 4096 bytes |
| `415` | another content type |
| `403` | `Origin` missing or not an allowed page origin |
| `429` | rate limited, with `Retry-After` |

`pushed:true` means "written to a socket", not "the watch has it" and not "signed in". A retry after `ack`
answers `200 {"pushed":true}`, so a page that lost the first answer still shows "Sent to your watch".

The decision is atomic: after the body has been read, the relay looks at the session again (it may have expired,
been cancelled or been filled meanwhile) and decides and stores without any pause in between. Of two messages
posted at the same moment exactly one is stored.

### 5.3 `GET /v1/sessions/<sid>` (page, status)

Requires an allowed `Origin` like the POST (`403` otherwise) and is rate limited (`429`).
`200 {"state":"open"|"submitted"|"delivered"|"cancelled","expiresIn":<seconds>}`, or `404` if the session is
unknown or expired. The page uses it once on load, to say "code no longer valid" or "already used" before the
user types a password, and to time out the form.

### 5.4 CORS

Allowed page origins are exact origins configured at the relay (`PAGE_ORIGINS`). Other addresses
that serve the page, for example a preview, are not allowed.

- `OPTIONS` on the two page routes is answered without touching a session: `204` for an allowed origin, `403`
  otherwise.
- For an allowed origin **every** answer on the page routes carries `Access-Control-Allow-Origin: <origin>`,
  `Vary: Origin` and `Access-Control-Expose-Headers: Retry-After`, rejections and errors included, so the page
  can read the status instead of seeing an opaque network error. A preflight answer also carries
  `Access-Control-Allow-Methods: GET, POST`, `Access-Control-Allow-Headers: Content-Type`,
  `Access-Control-Max-Age: 86400`.
- A platform error page (quota) has no CORS headers; the page then sees a network error and says "not
  available".
- The watch route never carries CORS headers.

`Origin` checks are abuse reduction, not authentication. Authentication is the token (reading) and the
knowledge of `sid` (writing).

### 5.5 Other paths

`GET /v1/health` gives `200 ok` (`HEAD` gives `200` without a body). Any other path gives `404`; a wrong method on
a known path `405` with `Allow`.
An internal error gives `503` with an empty body (and CORS headers on the page routes); nothing is logged.

### 5.6 WebSocket frames

| Direction | Frame | Meaning |
|---|---|---|
| relay → watch | text `ready <n>` | attached; `n` seconds until the expiry, 1..600 |
| relay → watch | binary | the envelope, unchanged |
| watch → relay | text `ack` | envelope received; only valid after the envelope was sent on this socket |
| watch → relay | text `cancel` | the user left the screen |

Close codes sent by the relay: `1000` done (after `ack` or `cancel`), `4000` expired, `4001` replaced by a newer
connection, `4002` protocol error (unknown text, a binary frame from the watch, a frame longer than 64
characters, `ack` before the envelope was sent on this socket). After `4002` the session is unchanged.

Keep-alive: WebSocket protocol pings from the client. No application-level ping.

## 6. Session lifecycle at the relay

```
(none) --create--> OPEN --POST--> SUBMITTED --ack--> CLOSED(delivered) --expiry--> (none)
                     |                |
                     +---- cancel ----+-----------> CLOSED(cancelled) --expiry--> (none)
                     +---- expiry ----+-----------> (none)
```

- Expiry: fixed 600 s after creation, never extended (not by reconnects, a submit or closing).
- Stored per session: `{state, expires, generation}`; while SUBMITTED the envelope (at most 4096 bytes) and its
  SHA-256; while CLOSED the outcome and that SHA-256; one alarm. No IP addresses, no tokens, no keys.
- `ack` deletes the envelope; the session becomes CLOSED(delivered). `cancel` deletes the envelope if there is
  one; the session becomes CLOSED(cancelled). This **tombstone** stays until the original expiry and refuses
  everything except the identical-bytes retry after `ack`.
- At the expiry the alarm closes every socket with `4000` and deletes all of the session's storage, the alarm
  included. Every request also compares the clock and cleans up if the alarm is late. If the alarm handler
  fails, it re-arms itself one minute later.

**What "one time" means.** Within a session's 600 seconds the relay accepts at most one envelope and hands it
only to the holder of the token; after `ack` or `cancel` nothing more is accepted or handed out. After the
expiry the relay keeps nothing and cannot recognise that `sid` any more: a later POST gets `404`, and only the
token holder could create a session under that `sid` again. The watch never does: it creates once per session
and drops the token at its own deadline, which is always earlier than the relay's. Keeping tombstones forever
would mean permanent per-session records, which contradicts the deletion goal; the guarantee is therefore
bounded in time.

**What "deleted" means.** Three different statements:

1. *No longer retrievable through the relay*: from `ack`, `cancel` or the expiry on.
2. *Active data deleted*: the envelope at `ack` or `cancel`, everything else at the expiry (at the latest ten
   minutes after the QR code appeared, plus a late alarm).
3. *Provider retention*: SQLite-backed Durable Objects have point-in-time recovery for up to 30 days, and the
   provider may keep operational logs. Neither can be deleted by us, and nothing is promised about them, in
   particular nothing about IP addresses. What may linger there is ciphertext; the key was never at the
   provider.

Switching off Workers Logs (`observability.enabled = false`) does not switch off every log the provider keeps.

## 7. Edge cases, timeouts and retries

How the watch, the page and the relay behave in the cases that are not the straight path. The texts in quotes
are what the user sees, in English.

| Case | Behaviour |
|---|---|
| The watch has no network when the screen opens | "No connection" with "Try again" and the manual sign-in. No QR code is shown. |
| The relay does not answer or refuses | While it shows "Connecting…" the watch tries the next relay it knows, if any. If none accepts: "not available right now, sign in on the watch". |
| The socket drops while the QR code is shown | The QR code stays, "Reconnecting…", `resume` with backoff (below) until the watch's own deadline. The relay sends a stored envelope again. The watch stays with the relay named in the QR code. |
| `resume` gets `404` or `410` | The session is gone at the relay: "The code has expired" and "New code". Never an implicit new session. |
| The page posts while the watch is disconnected | `202`; the page says "Open Wristcards on your watch and confirm". Delivered on `resume`. |
| The watch app is stopped (home, screen off) | The watch closes the socket and cancels scheduled reconnects, and keeps the session in memory. On return it resumes if its deadline has not passed, otherwise "expired". |
| The watch app's process dies | The session's secrets are gone (memory only). A stored envelope can no longer be opened by anyone and expires. A restored setup screen without a session goes back to the start. |
| Expiry | Relay: alarm, close `4000`. Watch: its own deadline, "The code has expired" and "New code". Page: a timer from `expiresIn`, "code no longer valid", the form cleared. |
| Expiry while "Sign in?" is shown | The confirmation has the same deadline: the credentials are dropped, "The code has expired". |
| Wrong key, tampered or garbage envelope, wrong size | Watch: `Invalid`, then `ack`, "That did not work" and "New code". Nothing from the payload is shown. |
| Unknown version | Watch: `Unsupported`, then `ack`, "Update Wristcards on the watch". Page with `v` other than 1 or an unknown `r`: "Reload this page. If that does not help, sign in on the watch." |
| Replay of an old envelope | Key and `sid` are used for one session only, and the additional data contains the `sid`: an envelope from another session fails the tag. Within a session the watch accepts exactly one binary frame; a second one is a protocol error. |
| The same bytes posted twice (retry, double tap) | The same answer again, also after `ack`. The page disables its button while sending. |
| Different bytes posted (second tab, second phone, or someone who photographed the QR code) | The first wins, the second gets `409`: "This code was already used. Show a new code." |
| Two POSTs at the same moment | Exactly one is stored (section 5.2). |
| The POST body arrives slowly | `408` after 10 s, nothing stored; the page's retry sends the identical bytes. |
| The page is opened after the code was used | Status `submitted` or `delivered`: an "already used" text and **no form**. |
| Sign-in fails on the watch | The error class text, "New code" and "Sign in on watch". The session is used up; a new code is needed. |
| The user declines on the watch (✕) | The credentials are dropped, back to the start screen. |
| Rate limited | Watch on `create`: the next relay, if any. Page on `429`: "Wait a minute and try again". |
| Clock skew | Irrelevant: the watch uses a monotonic clock, `ready <n>` and `expiresIn` are relative, and the protocol has no wall-clock timestamps. |

Watch: 6 s per relay until `ready`, 25 s for the whole "Connecting…" phase; reconnects with `mode=resume` and a
backoff of 1, 2, 4, 8, 15 s (cap) until its own deadline; it stays with the relay named in the QR code. `resume`
answered with `404` or `410` means "the code has expired"; it never creates a new session implicitly.

Page: `fetch` timeout 15 s; one automatic retry of the POST with the identical bytes after a network error.

No wall-clock time is exchanged: `ready <n>` and `expiresIn` are relative.

## 8. Rate limits and quotas

- Per client address (`CF-Connecting-IP`; an IPv6 address by its /64), per 60 s: watch connects 12, message
  posts 12, status reads 30. The limiter is approximate (it counts per location). A failing limiter lets requests
  through; the per-session limits still hold. Whether a relay without a limiter accepts requests is its own
  setting (the Cloudflare relay does not: `503`).
- Per POST: 4096 bytes, the whole body within 10 s.
- Per session (hard): 1 message, 4096 bytes, 1 socket, 600 s.

## 9. On the same Wi-Fi

The user can have the watch take the place of both the page's host and the relay. The code then is
`http://<address of the watch>:<port>/#r=w&id=<sid>&key=<key>`: the relay id `w` is reserved for this and means "where
this page came from". Only the page the watch serves knows it (`setup-page/watch/config.js`).

- The watch listens while such a code is valid, also when the app is in the background, and for 30 s after the
  message, on a free port of its Wi-Fi address. It serves the files of the page and answers sections 5.2 and 5.3 for
  its own `sid`, everything else with `404`. The envelope is the same.
- Different from sections 5.2 and 5.3: a POST needs `Content-Length`, `Origin` is not checked, and a connection that
  takes longer than 10 s is closed without a `408`. The page treats both alike.
- Page and relay are one origin, so there are no CORS headers. Section 5.1 and the rate limits do not apply; the read
  token is not used.
- Browsers have no WebCrypto on pages over plain HTTP. The page then brings its own AES-256-GCM (`setup-page/watch`).
- The key still never crosses the network, so nobody who only listens can read the message. There is no protection
  against somebody who replaces the page on its way: plain HTTP cannot tell. That is why the watch never switches to
  this way by itself and says "Only on a Wi-Fi you trust".

## 10. Room for later additions

A comparison code (shown on the watch and on the page, to confirm that the QR code came from the user's own watch)
can be added without a new protocol version: it can be computed on both sides from what the QR code already
carries, for example from `SHA-256("wristcards-setup-code-v1" ‖ sid ‖ key)`. The page ignores unknown fragment
names, so a later app can add a flag (say `c=1`) that a later page understands and an older page ignores.

## 11. Test vectors

[`vectors-v1.txt`](vectors-v1.txt) is generated by [`tools/make-vectors.mjs`](tools/make-vectors.mjs), an
independent test-only implementation of sealing and opening, and committed. `npm run vectors:check` regenerates it,
fails on any difference and opens every case.

Format: blocks separated by an empty line, one `name=value` per line, `#` starts a comment line.

- `kind=seal`: opening `envelope` with `key` and `sid_text` gives `expect` (`ok`, `invalid` or `unsupported`).
  Successful cases also carry `token`, `token_text`, `sid`, `key_text`, `nonce`, `server`, `user`, `password`,
  `payload`, `rid` and `url`; sealing `payload` with `key`, `nonce` and `sid_text` gives `envelope` byte for byte.
- `kind=b64`: `text` read as a `type` (`sid` 22, `key` 43, `token` 43 characters) gives `expect` (`ok` with the
  bytes in `hex`, or `invalid`).

Byte fields are lowercase hex. Nothing in the file was ever a real account.
