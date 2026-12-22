// Rate limits (PROTOCOL.md, section 8): a refusing limiter stops a request before it reaches the session object, a
// failing one lets it through, a missing one too unless the relay requires its limits, and the configured bindings
// limit per client address (IPv6 per /64).
import { env } from "cloudflare:workers";
import { describe, expect, it } from "vitest";
import worker, { allowed, limitKey } from "../src/index.js";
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

/** One request for each rate-limited route, all for one new session. */
async function limitedRequests() {
  const s = await newSession();
  return {
    s,
    requests: [
      watchRequest(s),
      new Request(`https://relay.test/v1/sessions/${s.sid}/message`, {
        method: "POST", body: envelope(), headers: { Origin: ORIGIN, "Content-Type": "application/octet-stream" },
      }),
      new Request(`https://relay.test/v1/sessions/${s.sid}`, { headers: { Origin: ORIGIN } }),
    ],
  };
}

/**
 * Sends `count` requests from one new address and returns their status codes. The limiter counts in windows
 * aligned to the clock minute; if a minute boundary fell into the run, the counts were split, so the run is
 * repeated once from another new address.
 * @param {number} count
 * @param {(ip: string, i: number) => Promise<Response>} send
 */
async function burst(count, send) {
  for (let attempt = 1; ; attempt++) {
    const minute = Math.floor(Date.now() / 60_000);
    const ip = freshIp();
    const codes = [];
    for (let i = 0; i < count; i++) codes.push((await send(ip, i)).status);
    if (Math.floor(Date.now() / 60_000) === minute || attempt === 2) return codes;
  }
}

describe("rate limits", () => {
  it("answers 429 with Retry-After and never reaches the object", async () => {
    const { s, requests } = await limitedRequests();
    const environment = /** @type {any} */ ({
      SESSIONS: untouchable, PAGE_ORIGINS: env.PAGE_ORIGINS, LIMIT_WATCH: refuse, LIMIT_POST: refuse, LIMIT_STATUS: refuse,
    });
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

  it("answers 503 without reaching the object when a required limiter is not bound", async () => {
    // The deployed configuration requires its limits.
    expect(env.REQUIRE_LIMITS).toBe("1");
    const { s, requests } = await limitedRequests();
    const environment = /** @type {any} */ ({ SESSIONS: untouchable, PAGE_ORIGINS: env.PAGE_ORIGINS, REQUIRE_LIMITS: "1" });
    for (const request of requests) {
      const res = await worker.fetch(request, environment);
      expect(res.status, request.url).toBe(503);
      expect(res.webSocket).toBeNull();
    }
    expect(await stored(s.sid)).toEqual({ entries: {}, alarm: null });
    await expect(allowed(undefined, "x", true)).rejects.toThrow();
  });

  it("still lets requests through when a required limiter fails", async () => {
    const s = await newSession();
    const res = await worker.fetch(
      watchRequest(s),
      /** @type {any} */ ({ SESSIONS: env.SESSIONS, PAGE_ORIGINS: env.PAGE_ORIGINS, LIMIT_WATCH: failing, REQUIRE_LIMITS: "1" }),
    );
    expect(res.status).toBe(101);
    expect(await record(/** @type {WebSocket} */ (res.webSocket)).next()).toMatch(/^ready \d+$/);
    expect(await allowed(failing, "x", true)).toBe(true);
  });

  it("keys the limit on the client address, IPv6 on its /64", async () => {
    /** @type {string[]} */
    const keys = [];
    const recording = { limit: async (/** @type {{ key: string }} */ o) => { keys.push(o.key); return { success: true }; } };
    const s = await newSession();
    for (const ip of ["203.0.113.7", "2001:db8:a:b:1:2:3:4", "2001:DB8:A:B::99", "::ffff:198.51.100.9"]) {
      await worker.fetch(
        new Request(`https://relay.test/v1/sessions/${s.sid}`, { headers: { Origin: ORIGIN, "CF-Connecting-IP": ip } }),
        /** @type {any} */ ({ SESSIONS: env.SESSIONS, PAGE_ORIGINS: env.PAGE_ORIGINS, LIMIT_STATUS: recording }),
      );
    }
    expect(keys).toEqual(["203.0.113.7", "2001:db8:a:b::/64", "2001:db8:a:b::/64", "198.51.100.9"]);
  });

  it("reads IPv6 addresses in every spelling and leaves anything else as it is", () => {
    const cases = [
      ["2001:0db8:0000:0001:0000:0000:0000:0001", "2001:db8:0:1::/64"],
      ["2001:db8:0:1::", "2001:db8:0:1::/64"],
      ["2001:db8::1", "2001:db8:0:0::/64"],
      ["::1", "0:0:0:0::/64"],
      ["::", "0:0:0:0::/64"],
      ["fe80::1:2:3:4", "fe80:0:0:0::/64"],
      ["64:ff9b::198.51.100.7", "64:ff9b:0:0::/64"],
      ["::ffff:203.0.113.200", "203.0.113.200"],
      ["198.51.100.7", "198.51.100.7"],
      // Not an address: used as it is.
      ["unknown", "unknown"],
      ["1:2:3:4:5:6:7:8:9", "1:2:3:4:5:6:7:8:9"],
      ["1::2::3", "1::2::3"],
      ["2001:db8::12345", "2001:db8::12345"],
      ["::ffff:1.2.3.256", "::ffff:1.2.3.256"],
      ["1:2:3:4:5:6:7::8", "1:2:3:4:5:6:7::8"],
    ];
    for (const [ip, key] of cases) expect(limitKey(ip), ip).toBe(key);
  });

  it("limits posts and status reads per address with the configured bindings", async () => {
    const s = await newSession();
    const posts = await burst(13, (ip) => post(s.sid, envelope(), { ip }));
    expect(posts.slice(0, 12).every((code) => code === 404), String(posts)).toBe(true);
    expect(posts[12]).toBe(429);
    // Another address is not affected.
    expect((await post(s.sid, envelope())).status).toBe(404);

    const reads = await burst(31, (ip) => status(s.sid, { ip }));
    expect(reads.slice(0, 30).every((code) => code === 404), String(reads)).toBe(true);
    expect(reads[30]).toBe(429);
  });

  it("limits watch connects per address with the configured binding", async () => {
    const codes = await burst(13, async (ip) => {
      const s = await newSession();
      return call(`/v1/sessions/${s.sid}/watch?mode=resume`, {
        ip, headers: { Upgrade: "websocket", Authorization: `Bearer ${s.tokenText}` },
      });
    });
    expect(codes.slice(0, 12).every((code) => code === 404), String(codes)).toBe(true);
    expect(codes[12]).toBe(429);
  });
});
