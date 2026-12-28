// The page as the watch serves it "on the same Wi-Fi": public/ with the config and the AES of watch/.
import assert from "node:assert/strict";
import { readdirSync, readFileSync } from "node:fs";
import { test } from "node:test";
import { parseVectors } from "../../relay/tools/make-vectors.mjs";
import { bundle } from "../build.mjs";
import { importKey, parseFragment, relayFor, seal } from "../public/protocol.js";

const read = (path) => readFileSync(new URL(path, import.meta.url), "utf8");
const bytes = (hex) => new Uint8Array(Buffer.from(hex, "hex"));
const text = (hex) => new TextDecoder("utf-8", { ignoreBOM: true }).decode(bytes(hex));
const vectors = parseVectors(read("../../relay/vectors-v1.txt")).filter((v) => v.kind === "seal" && v.expect === "ok");

// Node has crypto.subtle, a page over plain HTTP does not.
Object.defineProperty(globalThis, "crypto", { value: { getRandomValues: (b) => b } });
const { RELAYS } = await import("../watch/config.js");

test("without crypto.subtle the envelopes are still those of the shared vectors", async () => {
  assert.ok(vectors.length >= 6);
  for (const v of vectors) {
    const raw = bytes(v.key);
    const key = await importKey(raw);
    assert.ok(raw.every((byte) => byte === 0), "the caller's copy is gone");
    assert.deepEqual([Object.getOwnPropertyNames(key), Object.getOwnPropertySymbols(key)], [[], []]);
    const sealed = await seal(key, v.sid_text, { server: text(v.server), user: text(v.user), password: text(v.password) }, bytes(v.nonce));
    assert.equal(Buffer.from(sealed).toString("hex"), v.envelope, v.case);
  }
});

test("the watch is the only relay of its page", () => {
  assert.deepEqual(RELAYS, { w: "" });
  const [{ sid_text, key_text }] = vectors;
  assert.equal(typeof parseFragment(`#r=w&id=${sid_text}&key=${key_text}`), "object");
  assert.equal(relayFor(RELAYS, "w"), "");
  assert.equal(relayFor(RELAYS, "a"), null);
});

test("no relay on the internet has the watch's id", async () => {
  assert.equal("w" in (await import("../public/config.js")).RELAYS, false);
});

test("the bundle is what build.mjs makes, and the own files keep to the page's rules", async () => {
  assert.equal(read("../watch/gcm.js"), await bundle(), "run npm run build");
  assert.deepEqual(readdirSync(new URL("../watch", import.meta.url)).sort(), ["config.js", "gcm.js", "subtle.js"]);
  for (const name of ["config.js", "subtle.js"]) assert.doesNotMatch(read(`../watch/${name}`), /console\.|localStorage|innerHTML|\.decrypt\(|https?:\/\//);
});
