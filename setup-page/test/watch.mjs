// Test-only: a local relay (wrangler dev with the real Worker) and a watch that talks to it. The watch's side of
// the crypto is the independent implementation that also makes the vectors.
import { spawn } from "node:child_process";
import { randomInt, webcrypto } from "node:crypto";
import { mkdtempSync, rmSync } from "node:fs";
import { createServer } from "node:net";
import { tmpdir } from "node:os";
import { join } from "node:path";
import { fileURLToPath } from "node:url";
import { encodeB64url, sidForToken } from "../../relay/src/protocol.js";
import { open } from "../../relay/tools/make-vectors.mjs";

export const PAGE_ORIGIN = "https://setup.wristcards.mcdax.de";
/** The same page on the maintainer's server. */
export const FALLBACK_ORIGIN = "https://setup2.wristcards.mcdax.de";
const ROOT = fileURLToPath(new URL("..", import.meta.url));

function freePort() {
  return new Promise((resolve, reject) => {
    const server = createServer().on("error", reject).listen(0, "127.0.0.1", () => {
      const { port } = server.address();
      server.close(() => resolve(port));
    });
  });
}

/** Starts `wrangler …` on a free port and waits until `path` answers 200. */
export async function startWrangler(args, path) {
  const port = await freePort();
  const state = mkdtempSync(join(tmpdir(), "wristcards-wrangler-"));
  const child = spawn(process.execPath, [
    join(ROOT, "node_modules/wrangler/bin/wrangler.js"), ...args,
    "--ip", "127.0.0.1", "--port", String(port), "--persist-to", state,
  ], { cwd: ROOT, env: { ...process.env, WRANGLER_SEND_METRICS: "false", CI: "1" }, stdio: ["ignore", "pipe", "pipe"], detached: true });
  let log = "";
  for (const stream of [child.stdout, child.stderr]) stream.on("data", (d) => (log += d));
  const base = `http://127.0.0.1:${port}`;
  const stop = async () => {
    const gone = child.exitCode !== null || new Promise((resolve) => child.once("exit", resolve));
    try { process.kill(-child.pid, "SIGTERM"); } catch { /* already gone */ }
    await gone;
    rmSync(state, { recursive: true, force: true });
  };
  for (let i = 0; i < 240; i++) {
    if (child.exitCode !== null) break;
    if ((await fetch(base + path).catch(() => null))?.status === 200) return { base, stop };
    await new Promise((resolve) => setTimeout(resolve, 250));
  }
  await stop();
  throw new Error(`wrangler did not start:\n${log}`);
}

/** The relay Worker of ../../relay with its own configuration, for pages of `origin`. */
export function startRelay(origin = PAGE_ORIGIN) {
  return startWrangler(["dev", "--config", "../relay/wrangler.jsonc", "--var", `PAGE_ORIGINS:${origin}`], "/v1/health");
}

/** A client address of its own, because the relay counts requests per address. */
export const randomIp = () => `10.${randomInt(256)}.${randomInt(256)}.${randomInt(256)}`;

/**
 * Opens a session like the watch.
 * @param {string} relay
 * @param {{ ack?: boolean, page?: string, rid?: string }} [options] ack: acknowledge the envelope (default)
 */
export async function openWatch(relay, { ack = true, page = PAGE_ORIGIN, rid = "b" } = {}) {
  const token = webcrypto.getRandomValues(new Uint8Array(32));
  const key = webcrypto.getRandomValues(new Uint8Array(32));
  const sid = await sidForToken(token);
  const socket = new WebSocket(`${relay.replace(/^http/, "ws")}/v1/sessions/${sid}/watch?mode=create`, {
    headers: { Authorization: `Bearer ${encodeB64url(token)}`, "CF-Connecting-IP": randomIp() },
  });
  socket.binaryType = "arraybuffer";
  let ready;
  let failed;
  let received;
  const opened = new Promise((resolve, reject) => ([ready, failed] = [resolve, reject]));
  /** What the watch reads from the envelope: {result, server, user, password, size}. */
  const message = new Promise((resolve) => (received = resolve));
  socket.onmessage = async ({ data }) => {
    if (typeof data === "string") return ready();
    const envelope = new Uint8Array(data);
    if (ack) socket.send("ack");
    received({ ...(await open(key, sid, envelope)), size: envelope.length });
  };
  socket.onerror = () => failed(new Error("the relay refused the watch"));
  await opened;
  return {
    sid,
    keyText: encodeB64url(key),
    url: `${page}/#r=${rid}&id=${sid}&key=${encodeB64url(key)}`,
    message,
    cancel: () => socket.send("cancel"),
    close: () => socket.close(),
  };
}
