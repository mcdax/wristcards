// @ts-check
// Constants and small helpers of the setup protocol, version 1 (see ../PROTOCOL.md).
// No crypto on the envelope here: the relay never opens or builds one.

/** Seconds a session lives after it was created. Never extended. */
export const SESSION_SECONDS = 600;
/** Exact size of an envelope; the relay accepts 1..ENVELOPE_MAX bytes and stores them unchanged. */
export const ENVELOPE_MAX = 4096;
/** Milliseconds the front Worker waits for a whole POST body before it answers 408. */
export const BODY_TIMEOUT_MS = 10_000;
/** Largest text frame the watch may send (`ack`, `cancel`). */
export const FRAME_MAX = 64;
/** When an alarm handler fails, it tries again after this many milliseconds. */
export const ALARM_RETRY_MS = 60_000;
/** Seconds a client is told to wait after a rate limit refusal. */
export const RETRY_AFTER_SECONDS = 60;

export const CLOSE_DONE = 1000;
export const CLOSE_EXPIRED = 4000;
export const CLOSE_REPLACED = 4001;
export const CLOSE_PROTOCOL = 4002;

export const SID_CHARS = 22; // 16 bytes
export const TOKEN_CHARS = 43; // 32 bytes
export const KEY_CHARS = 43; // 32 bytes

const SID_PREFIX = new TextEncoder().encode("wristcards-setup-sid-v1");
const B64URL = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789-_";

/**
 * base64url without padding.
 * @param {Uint8Array} bytes
 * @returns {string}
 */
export function encodeB64url(bytes) {
  let out = "";
  let i = 0;
  for (; i + 3 <= bytes.length; i += 3) {
    const n = (bytes[i] << 16) | (bytes[i + 1] << 8) | bytes[i + 2];
    out += B64URL[n >> 18] + B64URL[(n >> 12) & 63] + B64URL[(n >> 6) & 63] + B64URL[n & 63];
  }
  const rest = bytes.length - i;
  if (rest === 1) {
    const n = bytes[i] << 16;
    out += B64URL[n >> 18] + B64URL[(n >> 12) & 63];
  } else if (rest === 2) {
    const n = (bytes[i] << 16) | (bytes[i + 1] << 8);
    out += B64URL[n >> 18] + B64URL[(n >> 12) & 63] + B64URL[(n >> 6) & 63];
  }
  return out;
}

/**
 * Decodes base64url text of exactly `chars` characters, canonical form only: the alphabet is checked, and the
 * bytes encoded again must give the same text (unused bits of the last character must be zero).
 * @param {unknown} text
 * @param {number} chars
 * @returns {Uint8Array | null} the bytes, or null if the text is not canonical
 */
export function decodeB64urlExact(text, chars) {
  if (typeof text !== "string" || text.length !== chars || chars % 4 === 1) return null;
  const values = new Array(text.length);
  for (let i = 0; i < text.length; i++) {
    const v = B64URL.indexOf(text[i]);
    if (v < 0) return null;
    values[i] = v;
  }
  const bytes = new Uint8Array(Math.floor((chars * 6) / 8));
  let acc = 0;
  let bits = 0;
  let j = 0;
  for (const v of values) {
    acc = (acc << 6) | v;
    bits += 6;
    if (bits >= 8) {
      bits -= 8;
      bytes[j++] = (acc >> bits) & 0xff;
    }
    acc &= (1 << bits) - 1;
  }
  return encodeB64url(bytes) === text ? bytes : null;
}

/** @param {unknown} text */
export function isCanonicalSid(text) {
  return decodeB64urlExact(text, SID_CHARS) !== null;
}

/**
 * sid = first 16 bytes of SHA-256("wristcards-setup-sid-v1" ‖ token bytes), as 22 base64url characters.
 * @param {Uint8Array} token 32 bytes
 * @returns {Promise<string>}
 */
export async function sidForToken(token) {
  const input = new Uint8Array(SID_PREFIX.length + token.length);
  input.set(SID_PREFIX, 0);
  input.set(token, SID_PREFIX.length);
  const digest = new Uint8Array(await crypto.subtle.digest("SHA-256", input));
  return encodeB64url(digest.subarray(0, 16));
}

/**
 * The token of an `Authorization: Bearer <token>` header, canonical 43 characters, or null.
 * @param {string | null} header
 * @returns {Uint8Array | null}
 */
export function bearerToken(header) {
  if (header === null) return null;
  const match = /^Bearer ([A-Za-z0-9_-]+)$/.exec(header);
  return match ? decodeB64urlExact(match[1], TOKEN_CHARS) : null;
}

/**
 * Allowed page origins: a space-separated list of exact origins.
 * @param {unknown} value
 * @returns {Set<string>}
 */
export function pageOrigins(value) {
  return new Set(typeof value === "string" ? value.split(/\s+/).filter(Boolean) : []);
}

/**
 * Seconds until `expires` (milliseconds), rounded up, within 0..SESSION_SECONDS.
 * @param {number} expires
 * @param {number} now
 */
export function secondsLeft(expires, now) {
  return Math.min(SESSION_SECONDS, Math.max(0, Math.ceil((expires - now) / 1000)));
}

/**
 * Reads a body up to `max` bytes. Stops reading as soon as more arrive, or once `ms` milliseconds have passed
 * without the end of the body (no deadline when `ms` is absent).
 * @param {ReadableStream<Uint8Array> | null} stream
 * @param {number} max
 * @param {number} [ms]
 * @returns {Promise<Uint8Array | "too large" | "too slow">}
 */
export async function readCapped(stream, max, ms) {
  if (stream === null) return new Uint8Array(0);
  const reader = stream.getReader();
  /** @type {ReturnType<typeof setTimeout> | undefined} */
  let timer;
  /** @type {Promise<"too slow"> | null} */
  const late = ms === undefined ? null : new Promise((resolve) => (timer = setTimeout(() => resolve("too slow"), ms)));
  const out = new Uint8Array(max);
  let length = 0;
  try {
    for (;;) {
      const next = await (late ? Promise.race([reader.read(), late]) : reader.read());
      if (next === "too slow") {
        reader.cancel().catch(() => {});
        return next;
      }
      if (next.done) return out.slice(0, length);
      if (length + next.value.length > max) {
        reader.cancel().catch(() => {});
        return "too large";
      }
      out.set(next.value, length);
      length += next.value.length;
    }
  } finally {
    clearTimeout(timer);
  }
}

/**
 * @param {ArrayBuffer | Uint8Array} bytes
 * @returns {Promise<string>} SHA-256 as lowercase hex
 */
export async function sha256Hex(bytes) {
  const digest = new Uint8Array(await crypto.subtle.digest("SHA-256", bytes));
  return Array.from(digest, (b) => b.toString(16).padStart(2, "0")).join("");
}
