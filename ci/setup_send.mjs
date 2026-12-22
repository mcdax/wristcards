#!/usr/bin/env node
// Plays the phone for tests of "Set up on phone": seals an account like the setup page (with the page's own
// protocol.js) and posts it to the relay. Needs Node 24, nothing else.
//
//   echo '{"url": "…", "relay": "…", "endpoint": "…", "user": "…", "password": "…"}' | node ci/setup_send.mjs
//
//   url        the text of the watch's QR code
//   relay      optional: base address to use instead of the page's table, for example http://127.0.0.1:8787
//   endpoint   server address, empty = AnkiWeb
//
// Prints one line {"result": "<code>"}, never anything from the input. The exit code is 0 only for "delivered".
//
//   delivered    the watch has fetched the message and acknowledged it. This does not mean "signed in": that
//                happens on the watch after a tap and is not reported to the relay.
//   undelivered  stored, but no watch fetched it within 30 s
//   used, cancelled, gone, busy, offline, unavailable, update   as on the page (update: relay id not in its table)
//   invalid      no usable setup URL
//   bad-input    stdin is not such a JSON object, or a field is empty or too long
import { RELAYS } from "../setup-page/public/config.js";
import { checkFields, importKey, parseFragment, relayFor, seal, status, submit } from "../setup-page/public/protocol.js";

const DELIVERY_MS = 30_000;
const POLL_MS = 2_500; // stays below the relay's 30 status requests per minute

async function send() {
  let input;
  let values;
  try {
    let text = "";
    for await (const chunk of process.stdin.setEncoding("utf8")) text += chunk;
    input = JSON.parse(text);
    values = { server: input.endpoint ?? "", user: input.user, password: input.password };
    if (Object.keys(checkFields(values)).length > 0) return "bad-input";
  } catch {
    return "bad-input";
  }

  if (!URL.canParse(input.url)) return "invalid";
  const page = new URL(input.url);
  const code = parseFragment(page.hash);
  if (typeof code === "string") return code;
  const relay = input.relay ? String(input.relay).replace(/\/+$/, "") : relayFor(RELAYS, code.rid);
  if (relay === null) return "update";
  const headers = { Origin: page.origin };

  const before = await status(relay, code.sid, headers);
  if (before.state === "submitted" || before.state === "delivered") return "used";
  if (before.state !== "open") return before.state;

  const envelope = await seal(await importKey(code.key), code.sid, values);
  const posted = await submit(relay, code.sid, envelope, headers);
  if (posted !== "sent" && posted !== "sent-away") return posted;

  const deadline = Date.now() + DELIVERY_MS;
  for (;;) {
    const { state } = await status(relay, code.sid, headers);
    if (state === "delivered" || state === "cancelled" || state === "gone") return state;
    if (Date.now() > deadline) return "undelivered";
    await new Promise((resolve) => setTimeout(resolve, POLL_MS));
  }
}

const result = await send().catch(() => "unavailable");
console.log(JSON.stringify({ result }));
process.exitCode = result === "delivered" ? 0 : 1;
