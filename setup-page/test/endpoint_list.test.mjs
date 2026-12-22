// The scripts that sign and check the list of relays and pages (relay/MANIFEST.md). The keys are made here and thrown away.
import assert from "node:assert/strict";
import { execFileSync, spawnSync } from "node:child_process";
import { mkdtempSync, readFileSync, rmSync, writeFileSync } from "node:fs";
import { tmpdir } from "node:os";
import { join } from "node:path";
import { after, test } from "node:test";
import { fileURLToPath } from "node:url";

const tool = (name) => fileURLToPath(new URL(`../../relay/tools/${name}`, import.meta.url));
const dir = mkdtempSync(join(tmpdir(), "wristcards-endpoints-"));
after(() => rmSync(dir, { recursive: true }));
const env = { ...process.env, GITHUB_ACTIONS: "" };
const run = (name, ...args) => spawnSync(tool(name), args, { encoding: "utf8", env });
const file = (name, text) => (writeFileSync(join(dir, name), text), join(dir, name));

const DAY = 86400;
const inDays = (days) => Math.floor(Date.now() / 1000) + days * DAY + 60;
const body = ({ expires = inDays(365), relays = "relay x https://relay.example\nrelay y https://b.example:8443\n", pages = "page https://setup2.wristcards.mcdax.de\n" } = {}) =>
  `wristcards-endpoints 1\nserial 3\nexpires ${expires}\n${relays}${pages}`;

const [k1, k2] = ["k1", "k2"].map((id) => {
  const path = join(dir, `${id}.pem`);
  execFileSync("openssl", ["ecparam", "-name", "prime256v1", "-genkey", "-noout", "-out", path]);
  const der = execFileSync("openssl", ["ec", "-in", path, "-pubout", "-outform", "DER"], { stdio: ["ignore", "pipe", "ignore"] });
  return { private: `${id}=${path}`, public: `${id}=${der.toString("base64")}` };
});
const sign = (text, ...keys) => {
  const list = file("list.txt", text);
  const result = run("sign-endpoints.sh", list, ...keys);
  assert.equal(result.status, 0, result.stderr);
  return readFileSync(list, "utf8");
};
const refused = (list, reason, ...keys) => {
  const result = run("verify-endpoints.sh", file("bad.txt", list), ...(keys.length ? keys : [k1.public]));
  assert.equal(result.status, 1, `accepted: ${reason}`);
  assert.match(result.stderr, reason);
};

test("a signed list passes, and signing again replaces the signatures", () => {
  const once = sign(body(), k1.private);
  assert.match(once, /b\.example:8443\npage https:\/\/setup2\.wristcards\.mcdax\.de\nsig k1 [\w+/=]+\n$/);
  const both = sign(once, k1.private, k2.private);
  assert.equal(both.match(/^sig /gm).length, 2);
  assert.ok(both.startsWith(body().slice(0, 28)));
  const result = run("verify-endpoints.sh", file("good.txt", both), k1.public, k2.public);
  assert.equal(result.status, 0, result.stderr);
  assert.match(result.stdout, /^ok: serial 3, relays: x y \(pages: 1, signatures: 2, days left: 365\)/);
  assert.equal(result.stderr, "");
});

test("changed, unsigned or wrongly signed lists are refused", () => {
  const good = sign(body(), k1.private);
  refused(good.replace("serial 3", "serial 4"), /signature of k1 does not match/);
  refused(good.replace("relay.example", "evil.example"), /does not match/);
  refused(body(), /not signed/);
  refused(good, /does not match/, k2.public.replace("k2", "k1"));
  refused(good, /unknown key k1/, k2.public);
  refused(`${good}relay c https://c.example\n`, /not allowed here/);
});

test("what the app would refuse is not signed, and the file stays", () => {
  for (const [text, reason] of [
    [body().replaceAll("\n", "\r\n"), /LF/],
    [body().replace("endpoints 1", "endpoints 2"), /line 1/],
    [body().replace("serial 3", "serial 03"), /line 2/],
    [body().replace("expires ", "expires  "), /line 3/],
    [body({ expires: inDays(-1) }), /expired/],
    [body({ relays: "" }), /not allowed here/],
    [body({ relays: "relay a http://a.example\n" }), /plain https/],
    [body({ relays: "relay a https://a.example/\n" }), /plain https/],
    [body({ relays: "relay a https://A.example\n" }), /plain https/],
    [body({ relays: "relay a https://a.example:70000\n" }), /plain https/],
    [body({ relays: "relay x https://a.example\nrelay x https://b.example\n" }), /twice/],
    [body({ relays: "relay x https://x.example\nrelay a https://a.example\n" }), /relay a is built into the app as https:\/\/relay01\./],
    [body({ relays: "relay x https://a.example\nnote hello\n" }), /not allowed here/],
    [body({ relays: [..."stuvwxyz1"].map((id) => `relay ${id} https://${id}.example\n`).join("") }), /1 to 8/],
    [body({ pages: "page https://setup2.evil.example\n" }), /not a page address/],
    [body({ pages: "page https://x.setup2.wristcards.mcdax.de\n" }), /not a page address/],
    [body({ pages: "page https://wristcards.mcdax.de\n" }), /not a page address/],
    [body({ pages: "page http://setup2.wristcards.mcdax.de\n" }), /not a page address/],
    [body({ pages: "page https://setup2.wristcards.mcdax.de\n".repeat(2) }), /twice/],
    [body({ pages: "page https://setup2.wristcards.mcdax.de\nrelay c https://c.example\n" }), /not allowed here/],
    [body({ pages: [..."abcde"].map((id) => `page https://${id}.wristcards.mcdax.de\n`).join("") }), /at most 4/],
  ]) {
    const list = file("list.txt", text);
    const result = run("sign-endpoints.sh", list, k1.private);
    assert.equal(result.status, 1, `signed: ${reason}`);
    assert.match(result.stderr, reason);
    assert.equal(readFileSync(list, "utf8"), text);
  }
});

test("other kinds of keys are refused", () => {
  const path = join(dir, "p384.pem");
  execFileSync("openssl", ["ecparam", "-name", "secp384r1", "-genkey", "-noout", "-out", path]);
  assert.match(run("sign-endpoints.sh", file("list.txt", body()), `k1=${path}`).stderr, /not an ECDSA P-256/);
});

test("warns before the list expires; an expired one only warns in CI", () => {
  const soon = file("soon.txt", sign(body({ expires: inDays(59) }), k1.private));
  assert.match(run("verify-endpoints.sh", soon, k1.public).stderr, /expires in 59 days/);
  // An expired list cannot be made with the script, so this one is signed by hand.
  const old = file("old.txt", body({ expires: inDays(-1) }));
  const signature = execFileSync("openssl", ["dgst", "-sha256", "-sign", k1.private.slice(3), old]).toString("base64");
  writeFileSync(old, `${readFileSync(old, "utf8")}sig k1 ${signature}\n`);
  assert.equal(run("verify-endpoints.sh", old, k1.public).status, 1);
  const allowed = run("verify-endpoints.sh", "--allow-expired", old, k1.public);
  assert.equal(allowed.status, 0, allowed.stderr);
  assert.match(allowed.stderr, /has expired/);
});
