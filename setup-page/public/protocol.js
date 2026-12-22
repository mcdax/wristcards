// @ts-check
// The page's side of the setup protocol, version 1 (../../relay/PROTOCOL.md). No DOM in here: app.js, the tests
// and ci/setup_send.mjs use the same code. There is no way to open an envelope in this file.

export const PAYLOAD_SIZE = 4067;
export const ENVELOPE_SIZE = 4096;
/** Longest field values in UTF-8 bytes. */
export const LIMITS = Object.freeze({ server: 2048, user: 256, password: 1024 });
export const TIMEOUT_MS = 15_000;

const B64URL = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789-_";
const utf8 = new TextEncoder();

/**
 * base64url without padding, canonical form only: exact length, alphabet, and unused bits must be zero.
 * @param {string | undefined} text
 * @param {number} length bytes
 * @returns {Uint8Array<ArrayBuffer> | null}
 */
export function decodeB64url(text, length) {
  if (text === undefined || text.length !== Math.ceil((length * 8) / 6)) return null;
  const bytes = new Uint8Array(length);
  let acc = 0;
  let bits = 0;
  let at = 0;
  for (const char of text) {
    const value = B64URL.indexOf(char);
    if (value < 0) return null;
    acc = (acc << 6) | value;
    bits += 6;
    if (bits >= 8) {
      bits -= 8;
      bytes[at++] = acc >> bits;
      acc &= (1 << bits) - 1;
    }
  }
  return acc === 0 ? bytes : null;
}

/**
 * Reads the fragment of the setup URL.
 * @param {string} hash with or without the leading "#"
 * @returns {{ rid: string, sid: string, key: Uint8Array<ArrayBuffer> } | "invalid" | "update"}
 */
export function parseFragment(hash) {
  /** @type {Map<string, string>} */
  const fields = new Map();
  for (const pair of hash.replace(/^#/, "").split("&")) {
    const eq = pair.indexOf("=");
    if (eq < 1) return "invalid";
    const name = pair.slice(0, eq);
    if (fields.has(name)) return "invalid";
    fields.set(name, pair.slice(eq + 1));
  }
  if ((fields.get("v") ?? "1") !== "1") return "update";
  const rid = fields.get("r");
  const sid = fields.get("id");
  const key = decodeB64url(fields.get("key"), 32);
  if (rid === undefined || !/^[a-z0-9]{1,4}$/.test(rid)) return "invalid";
  if (sid === undefined || decodeB64url(sid, 16) === null || key === null) return "invalid";
  return { rid, sid, key };
}

/**
 * The relay address for an id, or null if this page does not know it.
 * @param {Readonly<Record<string, string | null>>} relays
 * @param {string} rid
 */
export function relayFor(relays, rid) {
  return Object.hasOwn(relays, rid) ? relays[rid] : null;
}

/** @param {string} text */
export function byteLength(text) {
  return utf8.encode(text).length;
}

/**
 * What is wrong with the form's values, or an empty object.
 * @param {{ server: string, user: string, password: string }} values
 * @returns {{ server?: "tooLong", user?: "empty" | "tooLong", password?: "empty" | "tooLong" }}
 */
export function checkFields({ server, user, password }) {
  /** @type {ReturnType<typeof checkFields>} */
  const problems = {};
  if (byteLength(server.trim()) > LIMITS.server) problems.server = "tooLong";
  if (user.trim() === "") problems.user = "empty";
  else if (byteLength(user.trim()) > LIMITS.user) problems.user = "tooLong";
  if (password === "") problems.password = "empty";
  else if (byteLength(password) > LIMITS.password) problems.password = "tooLong";
  return problems;
}

/**
 * The plaintext: always 4067 bytes, so its size says nothing about the account.
 * @param {{ server: string, user: string, password: string }} values
 */
export function encodePayload(values) {
  if (Object.keys(checkFields(values)).length > 0) throw new RangeError("field empty or too long");
  const out = new Uint8Array(PAYLOAD_SIZE);
  out[0] = 1;
  let at = 1;
  for (const text of [values.server.trim(), values.user.trim(), values.password]) {
    const bytes = utf8.encode(text);
    out[at++] = bytes.length >> 8;
    out[at++] = bytes.length & 0xff;
    out.set(bytes, at);
    at += bytes.length;
    bytes.fill(0);
  }
  return out;
}

/**
 * Turns the raw key into one that can only encrypt and cannot be read back, and overwrites the raw bytes.
 * @param {Uint8Array<ArrayBuffer>} raw
 */
export async function importKey(raw) {
  try {
    return await crypto.subtle.importKey("raw", raw, "AES-GCM", false, ["encrypt"]);
  } finally {
    raw.fill(0);
  }
}

/**
 * Seals the form's values. Call it once per press of the button and post the same bytes again for a retry.
 * @param {CryptoKey} key
 * @param {string} sid
 * @param {{ server: string, user: string, password: string }} values
 * @param {Uint8Array<ArrayBuffer>} [nonce] only for the test vectors; random otherwise
 * @returns {Promise<Uint8Array<ArrayBuffer>>} the envelope, 4096 bytes
 */
export async function seal(key, sid, values, nonce = crypto.getRandomValues(new Uint8Array(12))) {
  const payload = encodePayload(values);
  try {
    const additionalData = utf8.encode(`wristcards-setup/v1|${sid}`);
    const sealed = await crypto.subtle.encrypt({ name: "AES-GCM", iv: nonce, additionalData, tagLength: 128 }, key, payload);
    const out = new Uint8Array(ENVELOPE_SIZE);
    out[0] = 1;
    out.set(nonce, 1);
    out.set(new Uint8Array(sealed), 13);
    return out;
  } finally {
    payload.fill(0);
  }
}

/**
 * One request to the relay.
 * @param {string} relay
 * @param {string} path
 * @param {RequestInit} init its signal is followed in addition to the timeout
 * @returns {Promise<{ status: number, body: any } | null>} null without an answer (network error, timeout or aborted)
 */
async function request(relay, path, init) {
  const abort = new AbortController();
  const timer = setTimeout(() => abort.abort(), TIMEOUT_MS);
  init.signal?.addEventListener("abort", () => abort.abort());
  try {
    const answer = await fetch(relay + path, {
      ...init,
      signal: abort.signal,
      cache: "no-store",
      credentials: "omit",
      redirect: "error",
      referrerPolicy: "no-referrer",
    });
    const body = answer.status === 200 ? await answer.json().catch(() => null) : null;
    return { status: answer.status, body };
  } catch {
    return null;
  } finally {
    clearTimeout(timer);
  }
}

/**
 * Asks once, before the form is shown, whether the code can still be used.
 * @param {string} relay
 * @param {string} sid
 * @param {HeadersInit} [headers] a browser sets Origin itself; ci/setup_send.mjs has to
 * @returns {Promise<{ state: "open", expiresIn: number }
 *   | { state: "submitted" | "delivered" | "cancelled" | "gone" | "busy" | "unavailable" }>}
 */
export async function status(relay, sid, headers) {
  const answer = await request(relay, `/v1/sessions/${sid}`, { headers });
  if (answer?.status === 404) return { state: "gone" };
  if (answer?.status === 429) return { state: "busy" };
  if (answer?.status !== 200) return { state: "unavailable" };
  const { state, expiresIn } = answer.body ?? {};
  if (state === "open" && Number.isFinite(expiresIn)) return { state, expiresIn };
  if (state === "submitted" || state === "delivered" || state === "cancelled") return { state };
  return { state: "unavailable" };
}

/** @type {Readonly<Record<number, "sent" | "sent-away" | "gone" | "used" | "cancelled" | "busy">>} */
const SUBMIT_RESULTS = Object.freeze({ 200: "sent", 202: "sent-away", 404: "gone", 409: "used", 410: "cancelled", 429: "busy" });

/**
 * Posts the envelope. Without an answer, or when the body arrived too slowly (408), it posts the identical bytes
 * once more, unless `signal` was aborted.
 * @param {string} relay
 * @param {string} sid
 * @param {Uint8Array<ArrayBuffer>} envelope
 * @param {Record<string, string>} [headers]
 * @param {AbortSignal} [signal]
 * @returns {Promise<"sent" | "sent-away" | "gone" | "used" | "cancelled" | "busy" | "offline" | "unavailable">}
 */
export async function submit(relay, sid, envelope, headers, signal) {
  const post = () => request(relay, `/v1/sessions/${sid}/message`, {
    method: "POST",
    headers: { ...headers, "Content-Type": "application/octet-stream" },
    body: envelope,
    signal,
  });
  let answer = await post();
  if ((answer === null || answer.status === 408) && !signal?.aborted) answer = await post();
  if (answer === null || answer.status === 408) return "offline";
  return SUBMIT_RESULTS[answer.status] ?? "unavailable";
}
