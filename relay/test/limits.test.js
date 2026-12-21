// Rate limits (PROTOCOL.md 1.8): a refusing limiter stops a request before it reaches the session object, a
// missing or failing one lets it through, and the configured bindings limit per client address.
import { env } from "cloudflare:workers";
import { describe, expect, it } from "vitest";
import worker, { allowed } from "../src/index.js";
import { ORIGIN, call, envelope, freshIp, newSession, post, record, status, stored } from "./helpers.js";

const refuse = { limit: async () => ({ success: false }) };
const failing = { limit: async () => { throw new Error("limiter down"); } };
const untouchable = {
  idFromName() { throw new Error("object touched"); },
  get() { throw new Error("object touched"); },
};

/** @param {{ tokenText: string, sid: string }} s */
function watchRequest(s) {
  return new Request(`https://relay.test/v1/sessions/${s.sid}/watch?mode=create`, {
    headers: { Upgrade: "websocket", Authorization: `Bearer ${s.tokenText}`, "CF-Connecting-IP": freshIp() },
  });
}

describe("rate limits", () => {
  it("answers 429 with Retry-After and never reaches the object", async () => {
    const s = await newSession();
    const environment = /** @type {any} */ ({
      SESSIONS: untouchable, PAGE_ORIGINS: env.PAGE_ORIGINS, LIMIT_WATCH: refuse, LIMIT_POST: refuse, LIMIT_STATUS: refuse,
    });
    const requests = [
      watchRequest(s),
      new Request(`https://relay.test/v1/sessions/${s.sid}/message`, {
        method: "POST", body: envelope(), headers: { Origin: ORIGIN, "Content-Type": "application/octet-stream" },
      }),
      new Request(`https://relay.test/v1/sessions/${s.sid}`, { headers: { Origin: ORIGIN } }),
    ];
    for (const request of requests) {
      const res = await worker.fetch(request, environment);
      expect(res.status).toBe(429);
      expect(res.headers.get("Retry-After")).toBe("60");
    }
    expect(await stored(s.sid)).toEqual({ entries: {}, alarm: null });
  });

  it("lets requests through when no limiter is bound or it fails", async () => {
    for (const limiter of [undefined, failing]) {
      const s = await newSession();
      const res = await worker.fetch(
        watchRequest(s),
        /** @type {any} */ ({ SESSIONS: env.SESSIONS, PAGE_ORIGINS: env.PAGE_ORIGINS, LIMIT_WATCH: limiter }),
      );
      expect(res.status).toBe(101);
      const socket = record(/** @type {WebSocket} */ (res.webSocket));
      expect(await socket.next()).toMatch(/^ready \d+$/);
    }
    expect(await allowed(undefined, "x")).toBe(true);
    expect(await allowed(failing, "x")).toBe(true);
    expect(await allowed(refuse, "x")).toBe(false);
  });

  it("keys the limit on the client address", async () => {
    /** @type {string[]} */
    const keys = [];
    const recording = { limit: async (/** @type {{ key: string }} */ o) => { keys.push(o.key); return { success: true }; } };
    const s = await newSession();
    await worker.fetch(
      new Request(`https://relay.test/v1/sessions/${s.sid}`, { headers: { Origin: ORIGIN, "CF-Connecting-IP": "203.0.113.7" } }),
      /** @type {any} */ ({ SESSIONS: env.SESSIONS, PAGE_ORIGINS: env.PAGE_ORIGINS, LIMIT_STATUS: recording }),
    );
    expect(keys).toEqual(["203.0.113.7"]);
  });

  it("limits posts and status reads per address with the configured bindings", async () => {
    const s = await newSession();
    const ip = freshIp();
    const posts = [];
    for (let i = 0; i < 13; i++) posts.push((await post(s.sid, envelope(), { ip })).status);
    expect(posts.slice(0, 12).every((code) => code === 404)).toBe(true);
    expect(posts[12]).toBe(429);
    // Another address is not affected.
    expect((await post(s.sid, envelope())).status).toBe(404);

    const reads = [];
    for (let i = 0; i < 31; i++) reads.push((await status(s.sid, { ip })).status);
    expect(reads.slice(0, 30).every((code) => code === 404)).toBe(true);
    expect(reads[30]).toBe(429);
  });

  it("limits watch connects per address with the configured binding", async () => {
    const ip = freshIp();
    const codes = [];
    for (let i = 0; i < 13; i++) {
      const s = await newSession();
      const res = await call(`/v1/sessions/${s.sid}/watch?mode=resume`, {
        ip, headers: { Upgrade: "websocket", Authorization: `Bearer ${s.tokenText}` },
      });
      codes.push(res.status);
    }
    expect(codes.slice(0, 12).every((code) => code === 404)).toBe(true);
    expect(codes[12]).toBe(429);
  });
});
