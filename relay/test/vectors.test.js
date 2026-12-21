// sid derivation and canonical base64url against the shared vectors (vectors-v1.txt; PROTOCOL.md, sections 1
// and 10).
// The same file is used by the page tests and the app's JVM tests.
import { describe, expect, it } from "vitest";
import vectorsText from "../vectors-v1.txt?raw";
import { decodeB64urlExact, encodeB64url, sidForToken } from "../src/protocol.js";

/** @param {string} text */
function parse(text) {
  return text
    .split(/\n\s*\n/)
    .map((chunk) => chunk.split("\n").filter((l) => l && !l.startsWith("#")))
    .filter((lines) => lines.length > 0)
    .map((lines) => Object.fromEntries(lines.map((l) => [l.slice(0, l.indexOf("=")), l.slice(l.indexOf("=") + 1)])));
}

/** @param {string} hex */
function fromHex(hex) {
  return new Uint8Array(hex.match(/../g)?.map((h) => parseInt(h, 16)) ?? []);
}

/** @param {Uint8Array} bytes */
function toHex(bytes) {
  return Array.from(bytes, (b) => b.toString(16).padStart(2, "0")).join("");
}

const vectors = parse(vectorsText);
const sessions = vectors.filter((v) => v.kind === "seal" && v.expect === "ok");
const spellings = vectors.filter((v) => v.kind === "b64");
const LENGTH = { sid: 22, key: 43, token: 43 };

describe("shared vectors", () => {
  it("has session and spelling cases", () => {
    expect(sessions.length).toBeGreaterThanOrEqual(5);
    expect(spellings.some((v) => v.expect === "invalid")).toBe(true);
  });

  it.each(sessions.map((v) => [v.case, v]))("derives the sid from the token: %s", async (_name, v) => {
    expect(await sidForToken(fromHex(v.token))).toBe(v.sid_text);
    expect(encodeB64url(fromHex(v.sid))).toBe(v.sid_text);
    expect(encodeB64url(fromHex(v.token))).toBe(v.token_text);
    expect(encodeB64url(fromHex(v.key))).toBe(v.key_text);
    expect(toHex(/** @type {Uint8Array} */ (decodeB64urlExact(v.token_text, 43)))).toBe(v.token);
    expect(v.url).toBe(`https://wristcards-setup.pages.dev/#r=${v.rid}&id=${v.sid_text}&key=${v.key_text}`);
    expect(fromHex(v.envelope)).toHaveLength(4096);
  });

  it.each(spellings.map((v) => [v.case, v]))("reads base64url strictly: %s", (_name, v) => {
    const bytes = decodeB64urlExact(v.text, LENGTH[/** @type {"sid" | "key" | "token"} */ (v.type)]);
    if (v.expect === "ok") expect(toHex(/** @type {Uint8Array} */ (bytes))).toBe(v.hex);
    else expect(bytes).toBeNull();
  });
});
