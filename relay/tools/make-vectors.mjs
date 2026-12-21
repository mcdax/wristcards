#!/usr/bin/env node
// Generates the shared test vectors of protocol version 1 (../vectors-v1.txt).
//
//   node tools/make-vectors.mjs > vectors-v1.txt         write the file
//   node tools/make-vectors.mjs --check vectors-v1.txt   fail if the committed file differs or a case does not
//                                                        open as its `expect` says
//
// This is a test-only, independent implementation of sealing AND opening (Node's WebCrypto, Buffer's base64url).
// The page has no open path and the watch no seal path; both are checked against these bytes instead.
// All inputs are derived from fixed labels, so the output is the same on every run.
import { readFileSync } from "node:fs";

const { subtle } = globalThis.crypto;
const enc = new TextEncoder();

export const PAGE_ORIGIN = "https://wristcards-setup.pages.dev";
const PAYLOAD_SIZE = 4067;
const ENVELOPE_SIZE = 4096;
const LIMITS = { server: [0, 2048], user: [1, 256], password: [1, 1024] };

/** @param {string} label */
async function fixed(label, length) {
  const out = new Uint8Array(length);
  let filled = 0;
  for (let i = 0; filled < length; i++) {
    const block = new Uint8Array(await subtle.digest("SHA-256", enc.encode(`wristcards-vectors-v1|${label}|${i}`)));
    out.set(block.subarray(0, Math.min(32, length - filled)), filled);
    filled += 32;
  }
  return out;
}

const hex = (b) => Buffer.from(b).toString("hex");
const b64url = (b) => Buffer.from(b).toString("base64url");
const concat = (...parts) => {
  const out = new Uint8Array(parts.reduce((n, p) => n + p.length, 0));
  let i = 0;
  for (const p of parts) {
    out.set(p, i);
    i += p.length;
  }
  return out;
};
const u16 = (n) => new Uint8Array([n >> 8, n & 0xff]);

async function sidFor(token) {
  const d = new Uint8Array(await subtle.digest("SHA-256", concat(enc.encode("wristcards-setup-sid-v1"), token)));
  return d.subarray(0, 16);
}

/** Payload v1 from raw field bytes; no checks, so broken payloads can be built on purpose. */
function payload(server, user, password, { version = 1, size = PAYLOAD_SIZE } = {}) {
  const body = concat(
    new Uint8Array([version]),
    u16(server.length), server,
    u16(user.length), user,
    u16(password.length), password,
  );
  const out = new Uint8Array(size);
  out.set(body.subarray(0, size));
  return out;
}

async function seal(key, nonce, sidText, plain, version = 1) {
  const k = await subtle.importKey("raw", key, "AES-GCM", false, ["encrypt"]);
  const aad = enc.encode(`wristcards-setup/v1|${sidText}`);
  const ct = new Uint8Array(await subtle.encrypt({ name: "AES-GCM", iv: nonce, additionalData: aad, tagLength: 128 }, k, plain));
  return concat(new Uint8Array([version]), nonce, ct);
}

/** The watch's rules (PROTOCOL.md, sections 3 and 4), written out independently. Returns "ok" | "invalid" | "unsupported". */
export async function open(key, sidText, envelope) {
  if (envelope.length !== ENVELOPE_SIZE) return { result: "invalid" };
  if (envelope[0] !== 1) return { result: "unsupported" };
  const k = await subtle.importKey("raw", key, "AES-GCM", false, ["decrypt"]);
  let plain;
  try {
    plain = new Uint8Array(await subtle.decrypt(
      { name: "AES-GCM", iv: envelope.subarray(1, 13), additionalData: enc.encode(`wristcards-setup/v1|${sidText}`), tagLength: 128 },
      k, envelope.subarray(13),
    ));
  } catch {
    return { result: "invalid" };
  }
  if (plain.length !== PAYLOAD_SIZE) return { result: "invalid" };
  if (plain[0] !== 1) return { result: "unsupported" };
  let at = 1;
  const fields = {};
  for (const name of ["server", "user", "password"]) {
    if (at + 2 > plain.length) return { result: "invalid" };
    const n = (plain[at] << 8) | plain[at + 1];
    at += 2;
    const [min, max] = LIMITS[name];
    if (n < min || n > max || at + n > plain.length) return { result: "invalid" };
    let text;
    try {
      text = new TextDecoder("utf-8", { fatal: true, ignoreBOM: true }).decode(plain.subarray(at, at + n));
    } catch {
      return { result: "invalid" };
    }
    if (name !== "password" && /[\p{Cc}\p{Cf}]/u.test(text)) return { result: "invalid" };
    fields[name] = text;
    at += n;
  }
  if (plain.subarray(at).some((b) => b !== 0)) return { result: "invalid" };
  return { result: "ok", ...fields };
}

function block(fields) {
  return Object.entries(fields).map(([k, v]) => `${k}=${v}`).join("\n");
}

async function session(label) {
  const token = await fixed(`${label}|token`, 32);
  const key = await fixed(`${label}|key`, 32);
  const nonce = await fixed(`${label}|nonce`, 12);
  const sid = await sidFor(token);
  return { token, key, nonce, sid, sidText: b64url(sid) };
}

function ascii(n, start) {
  return enc.encode((start + "x".repeat(n)).slice(0, n));
}

/** Text of exactly n UTF-8 bytes with multi-byte characters. */
function utf8Bytes(n) {
  let s = "";
  while (enc.encode(s + "ü").length <= n) s += "ü";
  while (enc.encode(s).length < n) s += "a";
  return enc.encode(s);
}

export async function generate() {
  const out = [];
  out.push(
    "# Wristcards phone setup, protocol version 1: shared test vectors. Generated by tools/make-vectors.mjs; do not edit.",
    "# Format: blocks separated by one empty line, one `name=value` per line, `#` starts a comment line.",
    "# Byte fields in lowercase hex: token, sid, key, nonce, server, user, password (UTF-8), payload, envelope.",
    "# Text fields: token_text, sid_text, key_text (base64url, no padding), rid, url.",
    "# kind=seal: opening `envelope` with `key` and `sid_text` gives `expect` (ok: the three fields; invalid; unsupported).",
    "# kind=b64:  `text` as a `type` (sid 22, key 43, token 43 characters) gives `expect` (ok with `hex`, or invalid).",
    "# Test data only. Nothing in here was ever a real account.",
    "",
  );

  const good = [
    ["basic", "a", "https://sync.example.org/", "alice@example.org", "correct horse battery staple"],
    ["ankiweb-empty-server", "a", "", "bob@example.com", "hunter2"],
    ["non-ascii", "b", "https://bücher.example/anki/", "Jürgen Ölmann 山田", "pässwörd ✓ 🔑 \"quoted\" \\ & = #"],
    ["minimum", "a", "", "u", "p"],
    ["password-with-spaces-and-controls", "a", "http://192.168.1.20:8080/", "ci", "  tab\tnewline\n  "],
  ];
  /** @type {Array<[string, string, Uint8Array, Uint8Array, Uint8Array]>} */
  const goodBytes = good.map(([c, r, s, u, p]) => [c, r, enc.encode(s), enc.encode(u), enc.encode(p)]);
  goodBytes.push(["maximum-lengths", "zzzz", ascii(2048, "https://"), utf8Bytes(256), utf8Bytes(1024)]);

  for (const [name, rid, server, user, password] of goodBytes) {
    const s = await session(name);
    const p = payload(server, user, password);
    const envelope = await seal(s.key, s.nonce, s.sidText, p);
    out.push(block({
      case: name, kind: "seal", expect: "ok", rid,
      token: hex(s.token), token_text: b64url(s.token),
      sid: hex(s.sid), sid_text: s.sidText,
      key: hex(s.key), key_text: b64url(s.key),
      nonce: hex(s.nonce),
      server: hex(server), user: hex(user), password: hex(password),
      payload: hex(p), envelope: hex(envelope),
      url: `${PAGE_ORIGIN}/#r=${rid}&id=${s.sidText}&key=${b64url(s.key)}`,
    }), "");
  }

  // Broken envelopes and payloads. Each is sealed correctly unless the case is about the sealing itself, so the
  // watch gets past the tag check and must reject the payload.
  const s = await session("negative");
  const server = enc.encode("https://sync.example.org/");
  const user = enc.encode("mallory");
  const password = enc.encode("secret");
  const good1 = await seal(s.key, s.nonce, s.sidText, payload(server, user, password));
  const flip = (bytes, index) => {
    const b = bytes.slice();
    b[index] ^= 1;
    return b;
  };
  const other = await session("other");
  const negatives = [
    ["tag-bit-flipped", "invalid", flip(good1, good1.length - 1)],
    ["ciphertext-bit-flipped", "invalid", flip(good1, 100)],
    ["nonce-bit-flipped", "invalid", flip(good1, 1)],
    ["wrong-sid-in-aad", "invalid", await seal(s.key, s.nonce, other.sidText, payload(server, user, password))],
    ["wrong-key", "invalid", await seal(other.key, s.nonce, s.sidText, payload(server, user, password))],
    ["envelope-4095-bytes", "invalid", good1.subarray(0, 4095)],
    ["envelope-4097-bytes", "invalid", concat(good1, new Uint8Array([0]))],
    ["envelope-version-2", "unsupported", concat(new Uint8Array([2]), good1.subarray(1))],
    ["envelope-version-0", "unsupported", concat(new Uint8Array([0]), good1.subarray(1))],
    ["payload-version-2", "unsupported", await seal(s.key, s.nonce, s.sidText, payload(server, user, password, { version: 2 }))],
    ["padding-not-zero", "invalid", await seal(s.key, s.nonce, s.sidText, (() => {
      const p = payload(server, user, password);
      p[PAYLOAD_SIZE - 1] = 1;
      return p;
    })())],
    ["server-2049-bytes", "invalid", await seal(s.key, s.nonce, s.sidText, payload(ascii(2049, "https://"), user, password))],
    ["user-257-bytes", "invalid", await seal(s.key, s.nonce, s.sidText, payload(server, ascii(257, "u"), password))],
    ["password-1025-bytes", "invalid", await seal(s.key, s.nonce, s.sidText, payload(server, user, ascii(1025, "p")))],
    ["user-empty", "invalid", await seal(s.key, s.nonce, s.sidText, payload(server, new Uint8Array(0), password))],
    ["password-empty", "invalid", await seal(s.key, s.nonce, s.sidText, payload(server, user, new Uint8Array(0)))],
    ["user-malformed-utf8", "invalid", await seal(s.key, s.nonce, s.sidText, payload(server, new Uint8Array([0x61, 0xc3, 0x28]), password))],
    ["password-malformed-utf8", "invalid", await seal(s.key, s.nonce, s.sidText, payload(server, user, new Uint8Array([0xed, 0xa0, 0x80])))],
    ["server-malformed-utf8", "invalid", await seal(s.key, s.nonce, s.sidText, payload(new Uint8Array([0x68, 0xff]), user, password))],
    ["user-control-character", "invalid", await seal(s.key, s.nonce, s.sidText, payload(server, enc.encode("mal\u0007lory"), password))],
    ["server-bidi-override", "invalid", await seal(s.key, s.nonce, s.sidText, payload(enc.encode("https://exa\u202eelpmaxe.org/"), user, password))],
    ["server-newline", "invalid", await seal(s.key, s.nonce, s.sidText, payload(enc.encode("https://a.example/\nb"), user, password))],
  ];
  for (const [name, expect, envelope] of negatives) {
    out.push(block({
      case: name, kind: "seal", expect,
      sid: hex(s.sid), sid_text: s.sidText,
      key: hex(s.key), key_text: b64url(s.key),
      envelope: hex(envelope),
    }), "");
  }

  // base64url spelling.
  const sidText = s.sidText;
  const keyText = b64url(s.key);
  const tokenText = b64url(s.token);
  const bumpLast = (t) => {
    // Same 6-bit prefix, different unused low bits: decodes to the same bytes, so it must be refused.
    const alphabet = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789-_";
    const v = alphabet.indexOf(t.at(-1));
    return t.slice(0, -1) + alphabet[v ^ 1];
  };
  const b64cases = [
    ["sid-canonical", "sid", sidText, "ok", hex(s.sid)],
    ["key-canonical", "key", keyText, "ok", hex(s.key)],
    ["token-canonical", "token", tokenText, "ok", hex(s.token)],
    ["sid-unused-bits-set", "sid", bumpLast(sidText), "invalid"],
    ["key-unused-bits-set", "key", bumpLast(keyText), "invalid"],
    ["token-unused-bits-set", "token", bumpLast(tokenText), "invalid"],
    ["sid-too-short", "sid", sidText.slice(0, 21), "invalid"],
    ["sid-too-long", "sid", sidText + "A", "invalid"],
    ["sid-with-padding", "sid", sidText + "==", "invalid"],
    ["sid-standard-alphabet-plus", "sid", "+" + sidText.slice(1), "invalid"],
    ["key-standard-alphabet-slash", "key", "/" + keyText.slice(1), "invalid"],
    ["key-too-short", "key", keyText.slice(0, 42), "invalid"],
    ["token-with-space", "token", " " + tokenText.slice(1), "invalid"],
    ["sid-empty", "sid", "", "invalid"],
  ];
  for (const [name, type, text, expect, bytes] of b64cases) {
    out.push(block({ case: name, kind: "b64", type, text, expect, ...(bytes ? { hex: bytes } : {}) }), "");
  }
  return out.join("\n");
}

/** Parses the vectors file into a list of `{name: value}` objects. */
export function parseVectors(text) {
  return text
    .split(/\n\s*\n/)
    .map((chunk) => chunk.split("\n").filter((l) => l && !l.startsWith("#")))
    .filter((lines) => lines.length > 0)
    .map((lines) => Object.fromEntries(lines.map((l) => [l.slice(0, l.indexOf("=")), l.slice(l.indexOf("=") + 1)])));
}

async function check(path) {
  const committed = readFileSync(path, "utf8");
  const fresh = await generate();
  let failures = 0;
  if (committed !== fresh) {
    console.error(`${path} differs from what tools/make-vectors.mjs generates; run npm run vectors`);
    failures++;
  }
  const dec = new TextDecoder();
  for (const v of parseVectors(committed)) {
    if (v.kind === "seal") {
      const r = await open(Buffer.from(v.key, "hex"), v.sid_text, Buffer.from(v.envelope, "hex"));
      let ok = r.result === v.expect;
      if (ok && v.expect === "ok") {
        ok = r.server === dec.decode(Buffer.from(v.server, "hex")) && r.user === dec.decode(Buffer.from(v.user, "hex"))
          && r.password === dec.decode(Buffer.from(v.password, "hex"))
          && hex(await sidFor(Buffer.from(v.token, "hex"))) === v.sid
          && Buffer.from(v.envelope, "hex").length === ENVELOPE_SIZE
          && enc.encode(v.url).length <= 134;
      }
      if (!ok) {
        console.error(`case ${v.case}: expected ${v.expect}, got ${r.result}`);
        failures++;
      }
    }
  }
  if (failures) process.exit(1);
  console.log(`${parseVectors(committed).length} vectors ok`);
}

if (import.meta.url === `file://${process.argv[1]}`) {
  if (process.argv[2] === "--check") await check(process.argv[3] ?? "vectors-v1.txt");
  else process.stdout.write(await generate());
}
