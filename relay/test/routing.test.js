// Routing, method checks, common headers, CORS and the origin rule (PROTOCOL.md, section 5).
import { env } from "cloudflare:workers";
import { describe, expect, it } from "vitest";
import worker from "../src/index.js";
import { ORIGIN, call, envelope, newSession, post, status, watch } from "./helpers.js";

/** @param {Response} res */
function expectCommonHeaders(res) {
  expect(res.headers.get("Cache-Control")).toBe("no-store");
  expect(res.headers.get("X-Content-Type-Options")).toBe("nosniff");
}

/** @param {Response} res */
function expectCors(res, origin = ORIGIN) {
  expect(res.headers.get("Access-Control-Allow-Origin")).toBe(origin);
  expect(res.headers.get("Vary")).toContain("Origin");
  expect(res.headers.get("Access-Control-Expose-Headers")).toBe("Retry-After");
}

/** @param {Response} res */
function expectNoCors(res) {
  expect(res.headers.get("Access-Control-Allow-Origin")).toBeNull();
}

describe("routing", () => {
  it("answers health with ok", async () => {
    const res = await call("/v1/health");
    expect(res.status).toBe(200);
    expect(await res.text()).toBe("ok");
    expectCommonHeaders(res);
    // HEAD as well (uptime monitors use it), without a body.
    const head = await call("/v1/health", { method: "HEAD" });
    expect(head.status).toBe(200);
    expect(await head.text()).toBe("");
    expectCommonHeaders(head);
  });

  it("answers unknown paths with 404", async () => {
    for (const path of ["/", "/v1", "/v2/health", "/v1/sessions", "/v1/sessions/", "/v1/sessions/x/y/z", "/favicon.ico"]) {
      const res = await call(path);
      expect(res.status, path).toBe(404);
      expectCommonHeaders(res);
    }
  });

  it("answers a bad or non-canonical sid with 404 without touching an object", async () => {
    const { sid } = await newSession();
    const last = sid.at(-1);
    // The last of 22 characters carries 4 unused bits; flipping the lowest one keeps the bytes, so it is the
    // same session spelled differently and must be refused.
    const nonCanonical = sid.slice(0, -1) + "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789-_"[
      "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789-_".indexOf(last) ^ 1];
    const failing = { idFromName() { throw new Error("object touched"); }, get() { throw new Error("object touched"); } };
    for (const bad of [sid.slice(1), sid + "A", sid.slice(0, -1) + "=", sid.slice(0, -1) + "+", nonCanonical, "%2e%2e"]) {
      for (const path of [`/v1/sessions/${bad}`, `/v1/sessions/${bad}/message`]) {
        const res = await worker.fetch(
          new Request(`https://relay.test${path}`, { headers: { Origin: ORIGIN } }),
          { SESSIONS: /** @type {any} */ (failing), PAGE_ORIGINS: env.PAGE_ORIGINS },
        );
        expect(res.status, path).toBe(404);
        expectCommonHeaders(res);
      }
    }
  });

  it("answers a wrong method on a known path with 405", async () => {
    const { sid } = await newSession();
    const cases = [
      ["/v1/health", "POST"],
      [`/v1/sessions/${sid}`, "POST"],
      [`/v1/sessions/${sid}`, "DELETE"],
      [`/v1/sessions/${sid}/message`, "GET"],
      [`/v1/sessions/${sid}/message`, "PUT"],
      [`/v1/sessions/${sid}/watch`, "POST"],
    ];
    for (const [path, method] of cases) {
      const res = await call(path, { method, headers: { Origin: ORIGIN } });
      expect(res.status, `${method} ${path}`).toBe(405);
      expect(res.headers.get("Allow")).toBeTruthy();
      expectCommonHeaders(res);
    }
  });

  it("answers with 503, CORS and an empty body when something fails inside", async () => {
    const { sid } = await newSession();
    const broken = { idFromName() { throw new Error("internal detail"); }, get() { throw new Error("x"); } };
    const res = await worker.fetch(
      new Request(`https://relay.test/v1/sessions/${sid}`, { headers: { Origin: ORIGIN } }),
      { SESSIONS: /** @type {any} */ (broken), PAGE_ORIGINS: env.PAGE_ORIGINS },
    );
    expect(res.status).toBe(503);
    expect(await res.text()).toBe("");
    expectCors(res);
    expectCommonHeaders(res);
  });
});

describe("CORS and origins", () => {
  it("answers a preflight for both page routes without an object", async () => {
    const { sid } = await newSession();
    const failing = { idFromName() { throw new Error("object touched"); }, get() { throw new Error("object touched"); } };
    for (const path of [`/v1/sessions/${sid}`, `/v1/sessions/${sid}/message`]) {
      const res = await worker.fetch(
        new Request(`https://relay.test${path}`, {
          method: "OPTIONS",
          headers: { Origin: ORIGIN, "Access-Control-Request-Method": "POST", "Access-Control-Request-Headers": "content-type" },
        }),
        { SESSIONS: /** @type {any} */ (failing), PAGE_ORIGINS: env.PAGE_ORIGINS },
      );
      expect(res.status).toBe(204);
      expectCors(res);
      expect(res.headers.get("Access-Control-Allow-Methods")).toBe("GET, POST");
      expect(res.headers.get("Access-Control-Allow-Headers")).toBe("Content-Type");
      expect(res.headers.get("Access-Control-Max-Age")).toBe("86400");
      expectCommonHeaders(res);
    }
  });

  it("refuses a preflight from a foreign origin", async () => {
    const { sid } = await newSession();
    const res = await call(`/v1/sessions/${sid}/message`, { method: "OPTIONS", headers: { Origin: "https://evil.example" } });
    expect(res.status).toBe(403);
    expectNoCors(res);
  });

  it("puts CORS headers on every answer to an allowed origin, rejections included", async () => {
    const s = await newSession();
    // 404: no such session (status and message)
    expectCors(await status(s.sid));
    const notFound = await post(s.sid, envelope());
    expect(notFound.status).toBe(404);
    expectCors(notFound);
    // 400 empty body, 413 too large, 415 wrong type
    const { socket } = await watch(s);
    await socket?.next();
    const empty = await post(s.sid, new Uint8Array(0));
    expect(empty.status).toBe(400);
    expectCors(empty);
    const large = await post(s.sid, new Uint8Array(4097));
    expect(large.status).toBe(413);
    expectCors(large);
    const type = await post(s.sid, envelope(), { type: "text/plain" });
    expect(type.status).toBe(415);
    expectCors(type);
    // 409 different second message
    expect((await post(s.sid, envelope(1))).status).toBe(200);
    const conflict = await post(s.sid, envelope(2));
    expect(conflict.status).toBe(409);
    expectCors(conflict);
    // 410 cancelled
    const t = await newSession();
    const second = await watch(t);
    await second.socket?.next();
    second.socket?.send("cancel");
    await second.socket?.closed;
    const gone = await post(t.sid, envelope());
    expect(gone.status).toBe(410);
    expectCors(gone);
    // 405
    const method = await call(`/v1/sessions/${s.sid}/message`, { method: "PUT", headers: { Origin: ORIGIN } });
    expect(method.status).toBe(405);
    expectCors(method);
  });

  it("puts CORS headers and Retry-After on 429", async () => {
    const { sid } = await newSession();
    const refuse = { limit: async () => ({ success: false }) };
    const environment = { SESSIONS: env.SESSIONS, PAGE_ORIGINS: env.PAGE_ORIGINS, LIMIT_POST: refuse, LIMIT_STATUS: refuse };
    for (const request of [
      new Request(`https://relay.test/v1/sessions/${sid}/message`, {
        method: "POST", body: envelope(), headers: { Origin: ORIGIN, "Content-Type": "application/octet-stream" },
      }),
      new Request(`https://relay.test/v1/sessions/${sid}`, { headers: { Origin: ORIGIN } }),
    ]) {
      const res = await worker.fetch(request, /** @type {any} */ (environment));
      expect(res.status).toBe(429);
      expect(res.headers.get("Retry-After")).toBe("60");
      expectCors(res);
    }
  });

  it("refuses a missing or foreign Origin on POST and on status", async () => {
    const s = await newSession();
    const { socket } = await watch(s);
    await socket?.next();
    const foreign = [
      null,
      "https://evil.example",
      "http://wristcards-setup.pages.dev",
      "https://wristcards-setup.pages.dev:443",
      "https://wristcards-setup.pages.dev.evil.example",
      // A hash or branch alias of the Pages project: an old or preview deployment must not reach this relay.
      "https://0123abcd.wristcards-setup.pages.dev",
      "https://main.wristcards-setup.pages.dev",
      "null",
    ];
    for (const origin of foreign) {
      const p = await post(s.sid, envelope(), { origin });
      expect(p.status, `POST ${origin}`).toBe(403);
      expectNoCors(p);
      const g = await status(s.sid, { origin });
      expect(g.status, `status ${origin}`).toBe(403);
      expectNoCors(g);
    }
    // Nothing was stored by the refused POSTs.
    const ok = await status(s.sid);
    expect(await ok.json()).toMatchObject({ state: "open" });
  });

  it("never puts CORS headers on the watch route", async () => {
    const s = await newSession();
    const res = await call(`/v1/sessions/${s.sid}/watch?mode=create`, { headers: { Origin: ORIGIN } });
    expect(res.status).toBe(426);
    expectNoCors(res);
  });
});
