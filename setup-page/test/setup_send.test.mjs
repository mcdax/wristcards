// ci/setup_send.mjs against the real Worker on a local relay, with a watch on the other end.
import assert from "node:assert/strict";
import { spawn } from "node:child_process";
import { after, before, test } from "node:test";
import { fileURLToPath } from "node:url";
import { openWatch, startRelay } from "./watch.mjs";

const TOOL = fileURLToPath(new URL("../../ci/setup_send.mjs", import.meta.url));
const ACCOUNT = { endpoint: "http://10.0.2.2:27701/", user: "marker-user", password: "marker-password ✓" };
let relay;
before(async () => (relay = await startRelay()));
after(() => relay?.stop());

function run(input) {
  return new Promise((resolve) => {
    const child = spawn(process.execPath, [TOOL], { stdio: ["pipe", "pipe", "pipe"] });
    let out = "";
    let err = "";
    child.stdout.on("data", (d) => (out += d));
    child.stderr.on("data", (d) => (err += d));
    child.on("exit", (code) => {
      assert.equal(err, "");
      assert.match(out, /^\{"result":"[a-z-]+"\}\n$/);
      resolve({ code, result: JSON.parse(out).result });
    });
    child.stdin.end(typeof input === "string" ? input : JSON.stringify(input));
  });
}

test("the watch receives the account, a second message is refused", async () => {
  const watch = await openWatch(relay.base);
  const input = { url: watch.url, relay: relay.base, ...ACCOUNT };
  assert.deepEqual(await run(input), { code: 0, result: "delivered" });
  assert.deepEqual(await watch.message, {
    result: "ok", server: ACCOUNT.endpoint, user: ACCOUNT.user, password: ACCOUNT.password, size: 4096,
  });
  assert.deepEqual(await run(input), { code: 1, result: "used" });
});

test("cancelled on the watch, unknown session, other origin", async () => {
  const watch = await openWatch(relay.base);
  watch.cancel();
  await new Promise((resolve) => setTimeout(resolve, 500));
  assert.deepEqual(await run({ url: watch.url, relay: relay.base, ...ACCOUNT }), { code: 1, result: "cancelled" });
  const unknown = watch.url.replace(watch.sid, "AAAAAAAAAAAAAAAAAAAAAA");
  assert.deepEqual(await run({ url: unknown, relay: `${relay.base}/`, ...ACCOUNT }), { code: 1, result: "gone" });
  const elsewhere = watch.url.replace("https://wristcards-setup.pages.dev", "https://evil.example");
  assert.deepEqual(await run({ url: elsewhere, relay: relay.base, ...ACCOUNT }), { code: 1, result: "unavailable" });
});

test("unusable input", async () => {
  const url = "https://wristcards-setup.pages.dev/#r=zz&id=AAAAAAAAAAAAAAAAAAAAAA&key=AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA";
  assert.deepEqual(await run("not json"), { code: 1, result: "bad-input" });
  assert.deepEqual(await run({ url, ...ACCOUNT, password: "" }), { code: 1, result: "bad-input" });
  assert.deepEqual(await run({ url: "nonsense", ...ACCOUNT }), { code: 1, result: "invalid" });
  assert.deepEqual(await run({ url: "https://wristcards-setup.pages.dev/", ...ACCOUNT }), { code: 1, result: "invalid" });
  assert.deepEqual(await run({ url, ...ACCOUNT }), { code: 1, result: "update" });
});
