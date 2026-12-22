# Signed relay list

When its built-in main relay fails, the watch looks for other relays in a small signed file, `relays-v1.txt`. The app
accepts it only with a signature of a key that is built into the app. Whoever hosts the file can therefore hide it,
but not change it. A missing, invalid or expired list does no harm: the watch uses its built-in relays.

```
wristcards-relays 1
serial 3
expires 1798675200
relay a https://relay.example
relay b https://relay02.example
sig k1 <signature>
```

- `serial`: goes up by one with every list. A watch never goes back to a lower one.
- `expires`: Unix seconds, suggested 12 months ahead. CI warns 60 days before.
- `relay <id> <address>`: 1 to 8 relays, the preferred one first. An id never changes its address: a relay that
  moves gets a new id. The setup page must know every relay before the list names it.
- `sig <key id> <signature>`: ECDSA P-256 with SHA-256 (DER, base64) over every byte before the first `sig` line.
- ASCII, LF line ends (also after the last line), at most 4096 bytes, nothing else in it.

The main relay, on Cloudflare, is built into the app; the list is where the fallback relays come from. It names the
main relay first, so that a watch that has stored the list still prefers it, then the fallbacks. One fallback relay is
built in as well, as the last resort when no valid list can be fetched.

The list is published on the maintainer's server, `https://relays.wristcards.mcdax.de/relays-v1.txt`. GitHub Pages
serves the same file from `docs/relays-v1.txt`, for when that server is down:
`https://mcdax.github.io/wristcards/relays-v1.txt`.

## Keys (once)

On the maintainer's own machine, never in the repository, CI or a shared password store. `k1` is the active key,
`k2` the reserve; keep them in different places, so that losing one needs no app update.

```sh
umask 077
openssl ecparam -name prime256v1 -genkey -noout -out k1.pem    # the same for k2.pem
openssl ec -in k1.pem -pubout -outform DER | openssl base64 -A  # the public key
```

Only the public keys go into the app: `RELAY_LIST_KEYS` in `SetupRelays.kt`, one line each: `"k1" to "<public key>",`.

A stolen key can point watches to other relays, which can block setups and see who connects. It cannot reach
passwords: the setup page's address is built into the app, and the page only talks to the relays it knows.

## A new list

1. A new relay first goes into the setup page (`setup-page/public/config.js` and `_headers`), and the page is deployed.
2. Edit `docs/relays-v1.txt`: relays, `serial` + 1, `expires` (12 months ahead:
   `echo $(($(date +%s) + 365 * 86400))`).
3. Sign and check, offline if you like:

   ```sh
   relay/tools/sign-relays.sh docs/relays-v1.txt k1=/path/to/k1.pem
   relay/tools/verify-relays.sh docs/relays-v1.txt    # against the keys in the app
   ```

4. Merge it through a pull request (GitHub Pages then serves it), then copy the same file to the maintainer's server.
