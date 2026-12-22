// Smoke test of a running relay, seen from outside (README.md in this directory). Node.js built-ins only.
//
//   node selfhost/smoke.mjs <base url> [--origin <page origin>] [--idle <seconds>] [--expiry]
//
// --origin  the only allowed page origin; default: all of PAGE_ORIGINS in wrangler.jsonc
// --idle    also leaves sessions alone for that long before using them; more than 10 s shows that they survive the
//           eviction of their object from memory
// --expiry  slow: also keeps an idle socket open for the session's whole life, 10 minutes on an unchanged relay
//
// Prints no tokens. Exit code 0 when every check passed.
import assert from "node:assert/strict";
import { readFileSync } from "node:fs";
import http from "node:http";
import https from "node:https";
import { setTimeout as sleep } from "node:timers/promises";
import { parseArgs } from "node:util";
import { ENVELOPE_MAX, encodeB64url, sidForToken } from "../src/protocol.js";

const { values: options, positionals } = parseArgs({
  allowPositionals: true,
  options: { origin: { type: "string" }, idle: { type: "string" }, expiry: { type: "boolean" } },
});
const base = (positionals[0] ?? "").replace(/\/$/, "");
if (!/^https?:\/\/[^/]+$/.test(base)) {
  console.error("usage: node selfhost/smoke.mjs <base url> [--origin <page origin>] [--idle <seconds>] [--expiry]");
  process.exit(2);
}

/** @param {string} name */
const text = (name) => readFileSync(new URL(name, import.meta.url), "utf8");
/** @param {string} source @param {RegExp} pattern */
const find = (source, pattern) => pattern.exec(source)?.[1] ?? assert.fail(`not found: ${pattern}`);

const wrangler = text("../wrangler.jsonc");
const pageOrigins = find(wrangler, /"PAGE_ORIGINS": "([^"]+)"/);
const origins = options.origin ? [options.origin] : pageOrigins.split(" ");
const origin = origins[0];

/** @param {number} n */
const randomBytes = (n) => crypto.getRandomValues(new Uint8Array(n));

async function newSession() {
  const token = randomBytes(32);
  return { sid: await sidForToken(token), token: encodeB64url(token) };
}

/** @param {string} path @param {RequestInit} [init] @param {string} [from] */
function call(path, init = {}, from = origin) {
  const headers = { ...init.headers, Origin: from };
  return fetch(base + path, { ...init, headers, signal: AbortSignal.timeout(15_000) });
}

/** @param {string} sid @param {BodyInit} body */
function post(sid, body) {
  const headers = { "Content-Type": "application/octet-stream" };
  return call(`/v1/sessions/${sid}/message`, /** @type {any} */ ({ method: "POST", headers, body, duplex: "half" }));
}

/** @param {string} sid */
async function state(sid) {
  const res = await call(`/v1/sessions/${sid}`);
  return res.status === 200 ? (await res.json()).state : res.status;
}

/**
 * The HTTP status of a watch connect that must be refused (WebSocket does not show it).
 * @param {string} sid @param {string} token @param {string} mode
 * @returns {Promise<number | undefined>}
 */
function refused(sid, token, mode) {
  return new Promise((resolve, reject) => {
    const req = (base.startsWith("https") ? https : http).get(`${base}/v1/sessions/${sid}/watch?mode=${mode}`, {
      agent: false,
      timeout: 15_000,
      headers: {
        Authorization: `Bearer ${token}`,
        Connection: "Upgrade",
        Upgrade: "websocket",
        "Sec-WebSocket-Version": "13",
        "Sec-WebSocket-Key": Buffer.from(randomBytes(16)).toString("base64"),
      },
    });
    req.on("response", (res) => resolve(res.resume().statusCode));
    req.on("upgrade", (res, socket) => (socket.destroy(), resolve(res.statusCode)));
    req.on("timeout", () => req.destroy(new Error("no answer")));
    req.on("error", reject);
  });
}

/**
 * Connects like the watch and waits for `ready <n>`.
 * @param {{ sid: string, token: string }} session @param {string} [mode]
 */
async function watch({ sid, token }, mode = "create") {
  const url = `${base.replace(/^http/, "ws")}/v1/sessions/${sid}/watch?mode=${mode}`;
  const ws = new WebSocket(url, /** @type {any} */ ({ headers: { Authorization: `Bearer ${token}` } }));
  ws.binaryType = "arraybuffer";
  /** @type {any[]} */
  const frames = [];
  let wake = () => {};
  /** @type {number | undefined} */
  let closed;
  ws.addEventListener("message", (event) => (frames.push(event.data), wake()));
  ws.addEventListener("close", (event) => ((closed = event.code), wake()));
  /** @param {() => boolean} done @param {number} seconds @param {string} what */
  async function until(done, seconds, what) {
    const deadline = Date.now() + seconds * 1000;
    while (!done()) {
      const left = deadline - Date.now();
      assert(left > 0, `${what}: nothing within ${seconds} s`);
      await Promise.race([new Promise((resolve) => (wake = () => resolve(undefined))), sleep(Math.min(left, 1000))]);
    }
  }
  const socket = {
    ws,
    seconds: 0,
    async next(what = "frame") {
      await until(() => frames.length > 0 || closed !== undefined, 10, what);
      assert(frames.length > 0, `${what}: closed with ${closed}`);
      return frames.shift();
    },
    /** The close code. */
    async closed(seconds = 10) {
      await until(() => closed !== undefined, seconds, "close");
      return closed;
    },
  };
  socket.seconds = Number(find(await socket.next("ready"), /^ready (\d+)$/));
  return socket;
}

/** @type {Array<[string, () => Promise<unknown>]>} */
const checks = [
  ["config.capnp has the compatibility date of wrangler.jsonc, the image its page origins", async () => {
    const date = find(wrangler, /"compatibility_date": "([^"]+)"/);
    assert.equal(find(text("config.capnp"), /compatibilityDate = "([^"]+)"/), date);
    assert.equal(find(text("Dockerfile"), /^ENV PAGE_ORIGINS="?([^"\n]+)/m), pageOrigins);
  }],

  ["health", async () => {
    const res = await call("/v1/health");
    assert.deepEqual([res.status, await res.text(), res.headers.get("Cache-Control")], [200, "ok", "no-store"]);
  }],

  ["CORS: every page origin is allowed, another one is not", async () => {
    const { sid } = await newSession();
    for (const from of [...origins, "https://evil.example"]) {
      const [preflight, status, allow] = origins.includes(from) ? [204, 404, from] : [403, 403, null];
      const path = `/v1/sessions/${sid}`;
      const asked = await call(`${path}/message`, { method: "OPTIONS" }, from);
      assert.deepEqual([asked.status, asked.headers.get("Access-Control-Allow-Origin")], [preflight, allow]);
      const read = await call(path, {}, from);
      assert.deepEqual([read.status, read.headers.get("Access-Control-Allow-Origin")], [status, allow]);
    }
  }],

  ["wrong token: refused, and no session appears", async () => {
    const [a, b] = [await newSession(), await newSession()];
    assert.equal(await refused(a.sid, b.token, "create"), 403);
    assert.equal(await state(a.sid), 404);
    assert.equal(await refused(a.sid, a.token, "resume"), 404);
  }],

  ["round trip, once only", async () => {
    const s = await newSession();
    const socket = await watch(s);
    assert(socket.seconds >= 1 && socket.seconds <= 600);
    assert.equal(await state(s.sid), "open");

    // Too large, with a Content-Length and without one; neither uses up the session.
    assert.equal((await post(s.sid, randomBytes(ENVELOPE_MAX + 1))).status, 413);
    assert.equal((await post(s.sid, new Blob([randomBytes(ENVELOPE_MAX + 1)]).stream())).status, 413);
    assert.equal(await state(s.sid), "open");

    const envelope = randomBytes(ENVELOPE_MAX);
    const sent = await post(s.sid, envelope);
    assert.deepEqual([sent.status, await sent.json()], [200, { pushed: true }]);
    assert.deepEqual(new Uint8Array(await socket.next("envelope")), envelope);
    socket.ws.send("ack");
    assert.equal(await socket.closed(), 1000);

    assert.equal(await state(s.sid), "delivered");
    assert.equal((await post(s.sid, envelope)).status, 200); // a retry of the page
    assert.equal((await post(s.sid, randomBytes(ENVELOPE_MAX))).status, 409);
    assert.equal(await refused(s.sid, s.token, "create"), 410);
    assert.equal(await refused(s.sid, s.token, "resume"), 410);
  }],

  ["a message sent while the watch is away arrives when it resumes", () => away(0)],
];

/** @param {number} seconds */
async function away(seconds) {
  const s = await newSession();
  const first = await watch(s);
  first.ws.close();
  await first.closed();
  await sleep(seconds * 1000);
  const envelope = randomBytes(ENVELOPE_MAX);
  assert.equal((await post(s.sid, envelope)).status, 202);
  await sleep(seconds * 1000);
  const second = await watch(s, "resume");
  assert.deepEqual(new Uint8Array(await second.next("envelope")), envelope);
  second.ws.send("cancel");
  assert.equal(await second.closed(), 1000);
  assert.equal(await state(s.sid), "cancelled");
}

if (options.idle) {
  const seconds = Number(options.idle);
  checks.push([`a socket and a session without one survive ${seconds} idle seconds`, async () => {
    const s = await newSession();
    const socket = await watch(s);
    await Promise.all([away(seconds), sleep(seconds * 1000)]);
    const envelope = randomBytes(ENVELOPE_MAX);
    assert.deepEqual(await (await post(s.sid, envelope)).json(), { pushed: true });
    assert.deepEqual(new Uint8Array(await socket.next("envelope")), envelope);
    socket.ws.send("ack");
    assert.equal(await socket.closed(), 1000);
  }]);
}

if (options.expiry) {
  checks.push(["expiry: the relay itself closes an idle socket with 4000 and forgets the session", async () => {
    const s = await newSession();
    const socket = await watch(s);
    const start = Date.now();
    // No request in between: only the object's alarm can close the socket.
    // The close frame comes on time, but workerd keeps the connection for another 10 s after an alarm, and Node.js
    // reports the close only when the connection has ended.
    assert.equal(await socket.closed(socket.seconds + 15), 4000);
    const lived = (Date.now() - start) / 1000;
    console.log(`  closed after ${lived.toFixed(1)} s, announced ${socket.seconds} s`);
    assert(lived > socket.seconds - 2, "closed too early");
    assert.equal(await state(s.sid), 404);
    assert.equal((await post(s.sid, randomBytes(ENVELOPE_MAX))).status, 404);
    assert.equal(await refused(s.sid, s.token, "resume"), 404);
  }]);
}

let failed = 0;
for (const [name, check] of checks) {
  try {
    await check();
    console.log(`ok    ${name}`);
  } catch (error) {
    failed++;
    console.log(`FAIL  ${name}\n      ${/** @type {Error} */ (error).message.replaceAll("\n", "\n      ")}`);
  }
}
process.exit(failed ? 1 : 0);
