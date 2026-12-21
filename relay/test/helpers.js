// Shared helpers for the relay tests. They run inside workerd; requests go through the Worker's real entry point
// (`exports.default.fetch`). Storage is isolated per test file, not per test, so every test makes its own session
// (own token, own sid) and its own client address (the rate limits count per address).
import { env, exports } from "cloudflare:workers";
import { runInDurableObject } from "cloudflare:test";
import { encodeB64url, sidForToken } from "../src/protocol.js";

export const ORIGIN = "https://wristcards-setup.pages.dev";
export const BASE = "https://relay.test";

/** @param {number} n */
export function randomBytes(n) {
  return crypto.getRandomValues(new Uint8Array(n));
}

/**
 * A random client address in 10.0.0.0/8. Random rather than counted, so that no two tests share an address and
 * its rate-limit counts, not even tests in different files (a counter would start at the same address in each).
 */
export function freshIp() {
  return `10.${[...randomBytes(3)].join(".")}`;
}

/** A new session: token, its text form and the sid derived from it. */
export async function newSession() {
  const token = randomBytes(32);
  return { token, tokenText: encodeB64url(token), sid: await sidForToken(token), ip: freshIp() };
}

/**
 * @param {string} path
 * @param {RequestInit & { ip?: string }} [init]
 */
export function call(path, init = {}) {
  const headers = new Headers(init.headers);
  if (!headers.has("CF-Connecting-IP")) headers.set("CF-Connecting-IP", init.ip ?? freshIp());
  return exports.default.fetch(new Request(BASE + path, { ...init, headers }));
}

/**
 * Opens the watch socket.
 * @param {{ tokenText: string, sid: string, ip: string }} s
 * @param {string} [mode]
 * @param {Record<string, string>} [extraHeaders]
 */
export async function watch(s, mode = "create", extraHeaders = {}) {
  const res = await call(`/v1/sessions/${s.sid}/watch?mode=${mode}`, {
    ip: s.ip,
    headers: { Upgrade: "websocket", Authorization: `Bearer ${s.tokenText}`, ...extraHeaders },
  });
  return { res, socket: res.webSocket ? record(res.webSocket) : null };
}

/**
 * Accepts a client socket and records what arrives.
 * @param {WebSocket} ws
 */
export function record(ws) {
  /** @type {Array<string | Blob | ArrayBuffer>} */
  const frames = [];
  /** @type {Array<() => void>} */
  let waiting = [];
  /** @type {(value: { code: number, reason: string }) => void} */
  let onClose = () => {};
  const closed = new Promise((resolve) => (onClose = resolve));
  ws.addEventListener("message", (event) => {
    // Binary frames arrive as Blob here; next() turns them into bytes.
    frames.push(event.data);
    const w = waiting;
    waiting = [];
    w.forEach((f) => f());
  });
  ws.addEventListener("close", (event) => {
    onClose({ code: event.code, reason: event.reason });
    const w = waiting;
    waiting = [];
    w.forEach((f) => f());
  });
  ws.accept();
  let read = 0;
  return {
    ws,
    frames,
    closed,
    /** The next frame that was not read yet; fails after `ms`. */
    async next(ms = 2000) {
      const deadline = Date.now() + ms;
      while (frames.length <= read) {
        if (Date.now() > deadline) throw new Error("no frame arrived");
        await new Promise((resolve) => {
          waiting.push(() => resolve(undefined));
          setTimeout(resolve, 50);
        });
      }
      const frame = frames[read++];
      if (typeof frame === "string") return frame;
      return new Uint8Array(frame instanceof Blob ? await frame.arrayBuffer() : frame.slice(0));
    },
    /** @param {string | Uint8Array} data */
    send(data) {
      ws.send(data);
    },
  };
}

/**
 * @param {string} sid
 * @param {BodyInit | null} body
 * @param {{ origin?: string | null, type?: string | null, ip?: string, headers?: Record<string, string> }} [options]
 */
export function post(sid, body, options = {}) {
  const headers = new Headers(options.headers);
  const origin = options.origin === undefined ? ORIGIN : options.origin;
  const type = options.type === undefined ? "application/octet-stream" : options.type;
  if (origin !== null) headers.set("Origin", origin);
  if (type !== null) headers.set("Content-Type", type);
  // A copy: the runtime may detach the buffer it sends, and tests compare with the original afterwards.
  const sent = body instanceof Uint8Array ? body.slice() : body;
  return call(`/v1/sessions/${sid}/message`, { method: "POST", body: sent, headers, ip: options.ip });
}

/**
 * @param {string} sid
 * @param {{ origin?: string | null, ip?: string }} [options]
 */
export function status(sid, options = {}) {
  const origin = options.origin === undefined ? ORIGIN : options.origin;
  return call(`/v1/sessions/${sid}`, { headers: origin === null ? {} : { Origin: origin }, ip: options.ip });
}

/** An envelope-sized body with recognisable bytes. */
export function envelope(fill = 7, size = 4096) {
  const bytes = randomBytes(size);
  bytes[0] = fill;
  return bytes;
}

/** @param {string} sid */
export function stub(sid) {
  return env.SESSIONS.get(env.SESSIONS.idFromName(sid));
}

/**
 * Everything the session object has stored: keys with values, and the alarm.
 * @param {string} sid
 */
export function stored(sid) {
  return runInDurableObject(stub(sid), async (_instance, state) => ({
    entries: Object.fromEntries(state.storage.kv.list()),
    alarm: await state.storage.getAlarm(),
  }));
}

/**
 * Changes the stored session, e.g. to move its expiry into the past.
 * @param {string} sid
 * @param {(meta: any) => any} change
 */
export function changeMeta(sid, change) {
  return runInDurableObject(stub(sid), (_instance, state) => {
    state.storage.kv.put("meta", change(state.storage.kv.get("meta")));
  });
}

/** @param {Uint8Array} a @param {Uint8Array} b */
export function sameBytes(a, b) {
  return a.length === b.length && a.every((x, i) => x === b[i]);
}
