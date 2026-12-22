import assert from "node:assert/strict";
import { readFileSync } from "node:fs";
import { after, beforeEach, test } from "node:test";
import { open, parseVectors } from "../../relay/tools/make-vectors.mjs";
import {
  byteLength, checkFields, decodeB64url, encodePayload, ENVELOPE_SIZE, importKey, parseFragment, PAYLOAD_SIZE, relayFor,
  seal, status, submit,
} from "../public/protocol.js";

const vectors = parseVectors(readFileSync(new URL("../../relay/vectors-v1.txt", import.meta.url), "utf8"));
const good = vectors.filter((v) => v.kind === "seal" && v.expect === "ok");
const bytes = (hex) => new Uint8Array(Buffer.from(hex, "hex"));
const hex = (b) => Buffer.from(b).toString("hex");
const text = (h) => new TextDecoder("utf-8", { ignoreBOM: true }).decode(bytes(h));
const fields = (v) => ({ server: text(v.server), user: text(v.user), password: text(v.password) });
const [basic] = good;
const SID = basic.sid_text;
const KEY = basic.key_text;

test("sealing gives the envelopes of the shared vectors byte for byte", async () => {
  assert.ok(good.length >= 6);
  for (const v of good) {
    assert.equal(hex(encodePayload(fields(v))), v.payload, v.case);
    const key = await importKey(bytes(v.key));
    assert.equal(hex(await seal(key, v.sid_text, fields(v), bytes(v.nonce))), v.envelope, v.case);
  }
});

test("setup URLs of the vectors parse to their session and key", () => {
  for (const v of good) {
    const code = parseFragment(new URL(v.url).hash);
    assert.deepEqual({ ...code, key: hex(code.key) }, { rid: v.rid, sid: v.sid_text, key: v.key }, v.case);
  }
});

test("only canonical base64url is accepted", () => {
  const cases = vectors.filter((v) => v.kind === "b64");
  assert.ok(cases.length >= 14);
  for (const v of cases) {
    const got = decodeB64url(v.text, v.type === "sid" ? 16 : 32);
    assert.equal(got && hex(got), v.expect === "ok" ? v.hex : null, v.case);
  }
});

test("fragment grammar", () => {
  const ok = `r=b&id=${SID}&key=${KEY}`;
  for (const hash of [`#${ok}`, `#key=${KEY}&id=${SID}&r=zz09`, `#${ok}&v=1`, `#${ok}&c=1`, `#${ok}&later=`]) {
    assert.equal(typeof parseFragment(hash), "object", hash);
  }
  for (const hash of [`#${ok}&v=2`, `#${ok}&v=`, `#${ok}&v=01`, "#v=2"]) assert.equal(parseFragment(hash), "update", hash);
  for (const hash of [
    "", "#", "#x", `#${ok}&`, `#&${ok}`, `#${ok}&r=b`, `#${ok}&c=1&c=1`, `#${ok}&v=1&v=1`,
    `#id=${SID}&key=${KEY}`, `#r=b&key=${KEY}`, `#r=b&id=${SID}`,
    `#r=B&id=${SID}&key=${KEY}`, `#r=&id=${SID}&key=${KEY}`, `#r=abcde&id=${SID}&key=${KEY}`,
    `#r=b&id=${SID}A&key=${KEY}`, `#r=b&id=${SID}&key=${KEY}=`, `#r=b&id=${SID}&key=${KEY.slice(1)}`,
    `#r=b&id=%41${SID.slice(1)}&key=${KEY}`,
  ]) assert.equal(parseFragment(hash), "invalid", hash);
});

test("relay ids: only the table's own entries with an address", () => {
  const relays = { a: null, b: "https://relay.example" };
  assert.equal(relayFor(relays, "b"), "https://relay.example");
  for (const rid of ["a", "c", "constructor", "toString"]) assert.equal(relayFor(relays, rid), null, rid);
});

test("field limits count UTF-8 bytes after trimming, the password stays as typed", () => {
  const base = { server: "", user: "u", password: "p" };
  assert.deepEqual(checkFields(base), {});
  assert.deepEqual(checkFields({ server: "", user: "  ", password: "" }), { user: "empty", password: "empty" });
  assert.deepEqual(checkFields({ server: ` ${"s".repeat(2048)} `, user: ` ${"ü".repeat(128)} `, password: "ü".repeat(512) }), {});
  assert.deepEqual(checkFields({ server: "s".repeat(2049), user: "ü".repeat(128) + "a", password: "ü".repeat(512) + "a" }), {
    server: "tooLong", user: "tooLong", password: "tooLong",
  });
  assert.deepEqual(checkFields({ ...base, password: " " }), {});
  assert.equal(byteLength("✓"), 3);
  assert.throws(() => encodePayload({ ...base, user: "" }), RangeError);
  assert.equal(encodePayload(base).length, PAYLOAD_SIZE);
});

test("every sealing uses a fresh nonce and the watch reads trimmed server and user, unchanged password", async () => {
  const raw = bytes(basic.key);
  const key = await importKey(raw);
  assert.ok(raw.every((b) => b === 0), "raw key overwritten");
  assert.equal(key.extractable, false);
  assert.deepEqual(key.usages, ["encrypt"]);
  const values = { server: " https://sync.example.org/ ", user: "\talice ", password: " pass word " };
  const one = await seal(key, SID, values);
  const two = await seal(key, SID, values);
  assert.equal(one.length, ENVELOPE_SIZE);
  assert.notEqual(hex(one.subarray(1, 13)), hex(two.subarray(1, 13)));
  assert.deepEqual(await open(bytes(basic.key), SID, one), {
    result: "ok", server: "https://sync.example.org/", user: "alice", password: " pass word ",
  });
});

// --- requests, against a stub fetch ---

const realFetch = globalThis.fetch;
/** @type {Array<{ url: string, init: any, body: string | undefined }>} */
let calls = [];
/** Answers in order; `null` is a network error. */
function answers(...list) {
  globalThis.fetch = async (url, init) => {
    calls.push({ url, init, body: init.body && hex(init.body) });
    const next = list.shift();
    assert.notEqual(next, undefined, "one request too many");
    if (next === null) throw new TypeError("network");
    const [code, body] = Array.isArray(next) ? next : [next];
    return new Response(code === 204 ? null : JSON.stringify(body ?? {}), { status: code });
  };
}
beforeEach(() => (calls = []));
after(() => (globalThis.fetch = realFetch));

test("submit: every answer of the relay", async () => {
  const envelope = crypto.getRandomValues(new Uint8Array(ENVELOPE_SIZE));
  for (const [code, want] of [
    [200, "sent"], [202, "sent-away"], [404, "gone"], [409, "used"], [410, "cancelled"], [429, "busy"],
    [400, "unavailable"], [403, "unavailable"], [413, "unavailable"], [415, "unavailable"], [500, "unavailable"], [503, "unavailable"],
  ]) {
    calls = [];
    answers(code);
    assert.equal(await submit("https://r.example", SID, envelope), want, String(code));
    assert.equal(calls.length, 1);
    assert.equal(calls[0].url, `https://r.example/v1/sessions/${SID}/message`);
    assert.equal(calls[0].init.method, "POST");
    assert.deepEqual(calls[0].init.headers, { "Content-Type": "application/octet-stream" });
    assert.equal(calls[0].init.credentials, "omit");
  }
});

test("submit: one retry with the identical bytes after a network error or 408", async () => {
  const envelope = crypto.getRandomValues(new Uint8Array(ENVELOPE_SIZE));
  for (const [list, want] of [
    [[null, 200], "sent"], [[408, 202], "sent-away"], [[null, 503], "unavailable"], [[null, null], "offline"], [[408, 408], "offline"],
  ]) {
    calls = [];
    answers(...list);
    assert.equal(await submit("https://r.example", SID, envelope), want);
    assert.equal(calls.length, 2);
    assert.equal(calls[0].body, hex(envelope));
    assert.equal(calls[1].body, calls[0].body);
  }
});

test("submit: an answer that never comes is given up after 15 s", async (t) => {
  t.mock.timers.enable({ apis: ["setTimeout"] });
  let started = 0;
  globalThis.fetch = (_url, { signal }) => new Promise((_resolve, reject) => {
    started++;
    signal.addEventListener("abort", () => reject(new DOMException("aborted", "AbortError")));
  });
  const result = submit("https://r.example", SID, new Uint8Array(ENVELOPE_SIZE));
  for (let i = 0; i < 2; i++) {
    while (started <= i) await new Promise((resolve) => setImmediate(resolve));
    t.mock.timers.tick(15_000);
  }
  assert.equal(await result, "offline");
});

test("status: states, missing sessions and unusable answers", async () => {
  for (const [answer, want] of [
    [[200, { state: "open", expiresIn: 17 }], { state: "open", expiresIn: 17 }],
    [[200, { state: "submitted", expiresIn: 5 }], { state: "submitted" }],
    [[200, { state: "delivered", expiresIn: 5 }], { state: "delivered" }],
    [[200, { state: "cancelled", expiresIn: 5 }], { state: "cancelled" }],
    [404, { state: "gone" }], [429, { state: "busy" }], [403, { state: "unavailable" }], [503, { state: "unavailable" }],
    [[200, { state: "open" }], { state: "unavailable" }], [[200, { state: "<b>" }], { state: "unavailable" }],
    [[200, null], { state: "unavailable" }], [null, { state: "unavailable" }],
  ]) {
    answers(answer);
    assert.deepEqual(await status("https://r.example", SID), want);
  }
  assert.equal(calls[0].url, `https://r.example/v1/sessions/${SID}`);
});
