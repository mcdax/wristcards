// Post-deploy check of the watch route (README.md, "Check after the deploy"): connects like a watch, with a
// throwaway token, expects `ready <n>` and then cancels the session it created. Prints no token.
//
//   node tools/probe-watch.mjs https://<relay host>
//
// Exit code 0 when `ready <n>` arrived, 1 otherwise. Needs Node.js 22.19 or newer (built-in WebSocket).
import { encodeB64url, sidForToken } from "../src/protocol.js";

const relay = process.argv[2];
if (!relay || !/^https?:\/\/[^/]+\/?$/.test(relay)) {
  console.error("usage: node tools/probe-watch.mjs https://<relay host>");
  process.exit(2);
}

const token = crypto.getRandomValues(new Uint8Array(32));
const sid = await sidForToken(token);
const url = `${relay.replace(/^http/, "ws").replace(/\/$/, "")}/v1/sessions/${sid}/watch?mode=create`;
// Node's WebSocket takes extra headers here; it sends no Origin header, like the watch.
const ws = new WebSocket(url, /** @type {any} */ ({ headers: { Authorization: `Bearer ${encodeB64url(token)}` } }));

/** @param {number} code @param {string} message */
function done(code, message) {
  clearTimeout(timer);
  (code === 0 ? console.log : console.error)(message);
  process.exitCode = code;
}

const timer = setTimeout(() => {
  done(1, "failed: no `ready` within 10 s");
  ws.close();
}, 10_000);

ws.addEventListener("message", (event) => {
  const text = String(event.data);
  if (/^ready \d+$/.test(text)) {
    done(0, `ok: ${text} (session ${sid}, now cancelled)`);
    ws.send("cancel");
  } else {
    done(1, `failed: unexpected first frame ${JSON.stringify(text.slice(0, 40))}`);
    ws.close();
  }
});
ws.addEventListener("error", () => done(1, "failed: the relay did not accept the WebSocket (an answer other than 101?)"));
ws.addEventListener("close", (event) => {
  if (process.exitCode === undefined) done(1, `failed: closed with ${event.code} before \`ready\``);
});
