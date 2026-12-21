// The watch side: authentication, create vs resume, replaced sockets, frames, and that the token never reaches
// the session object (PROTOCOL.md, sections 5.1, 5.6 and 6).
import { env } from "cloudflare:workers";
import { runDurableObjectAlarm, runInDurableObject } from "cloudflare:test";
import { describe, expect, it } from "vitest";
import worker from "../src/index.js";
import { encodeB64url } from "../src/protocol.js";
import {
  call, changeMeta, envelope, newSession, post, randomBytes, record, sameBytes, status, stored, stub, watch,
} from "./helpers.js";

/** Gives the relay time to process what is in flight. */
const settle = () => new Promise((resolve) => setTimeout(resolve, 100));

const ALPHABET = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789-_";

/** @param {string} sid @param {Record<string, string>} headers @param {string} [mode] */
function rawWatch(sid, headers, mode = "create") {
  return call(`/v1/sessions/${sid}/watch?mode=${mode}`, { headers });
}

/** @param {string} text */
function readyLeft(text) {
  const match = /^ready (\d+)$/.exec(String(text));
  expect(match, String(text)).not.toBeNull();
  return Number(match?.[1]);
}

describe("watch authentication", () => {
  it("wants a WebSocket upgrade", async () => {
    const s = await newSession();
    const res = await rawWatch(s.sid, { Authorization: `Bearer ${s.tokenText}` });
    expect(res.status).toBe(426);
    expect(res.headers.get("Upgrade")).toBe("websocket");
  });

  it("wants a known mode", async () => {
    const s = await newSession();
    const headers = { Upgrade: "websocket", Authorization: `Bearer ${s.tokenText}` };
    expect((await call(`/v1/sessions/${s.sid}/watch`, { headers })).status).toBe(400);
    expect((await rawWatch(s.sid, headers, "open")).status).toBe(400);
    expect((await rawWatch(s.sid, headers, "")).status).toBe(400);
  });

  it("refuses a missing, malformed, non-canonical or foreign token", async () => {
    const s = await newSession();
    const other = await newSession();
    const last = ALPHABET.indexOf(s.tokenText.at(-1) ?? "A");
    const nonCanonical = s.tokenText.slice(0, -1) + ALPHABET[last ^ 1];
    const authorizations = [
      null,
      "",
      "Bearer",
      `Bearer ${s.tokenText.slice(1)}`,
      `Bearer ${s.tokenText}A`,
      `Bearer ${s.tokenText.slice(0, -1)}=`,
      `Bearer ${nonCanonical}`,
      `bearer ${s.tokenText}`,
      `Basic ${s.tokenText}`,
      `Bearer  ${s.tokenText}`,
      `Bearer ${other.tokenText}`,
    ];
    for (const authorization of authorizations) {
      /** @type {Record<string, string>} */
      const headers = { Upgrade: "websocket" };
      if (authorization !== null) headers.Authorization = authorization;
      const res = await rawWatch(s.sid, headers);
      expect(res.status, String(authorization)).toBe(403);
      expect(res.webSocket).toBeNull();
    }
    const { entries } = await stored(s.sid);
    expect(entries).toEqual({});
  });

  it("refuses a request with an Origin header (browsers always send one)", async () => {
    const s = await newSession();
    const { res } = await watch(s, "create", { Origin: "https://wristcards-setup.pages.dev" });
    expect(res.status).toBe(403);
  });
});

describe("create and resume", () => {
  it("creates a session and says how long it has left", async () => {
    const s = await newSession();
    const { res, socket } = await watch(s);
    expect(res.status).toBe(101);
    expect(res.webSocket).not.toBeNull();
    const left = readyLeft(/** @type {string} */ (await socket?.next()));
    // Not an exact 600: time passes between creating the session and the frame.
    expect(left).toBeGreaterThanOrEqual(590);
    expect(left).toBeLessThanOrEqual(600);
    const { entries, alarm } = await stored(s.sid);
    expect(entries.meta).toMatchObject({ state: "open", generation: 1 });
    expect(alarm).toBe(entries.meta.expires);
  });

  it("writes a new session once", async () => {
    const s = await newSession();
    const puts = await runInDurableObject(stub(s.sid), async (instance, state) => {
      const kv = /** @type {any} */ (instance).ctx.storage.kv;
      expect(kv).toBe(state.storage.kv);
      const put = kv.put;
      /** @type {string[]} */
      const keys = [];
      kv.put = (/** @type {string} */ key, /** @type {unknown} */ value) => (keys.push(key), put.call(kv, key, value));
      try {
        const res = await /** @type {any} */ (instance).watch("create");
        expect(res.status).toBe(101);
        res.webSocket.accept();
        res.webSocket.close(1000);
      } finally {
        kv.put = put;
      }
      return keys;
    });
    expect(puts).toEqual(["meta"]);
    expect((await stored(s.sid)).entries.meta).toMatchObject({ state: "open", generation: 1 });
  });

  it("never creates a session on resume", async () => {
    const s = await newSession();
    const { res } = await watch(s, "resume");
    expect(res.status).toBe(404);
    expect(await stored(s.sid)).toEqual({ entries: {}, alarm: null });
  });

  it("attaches a second create to the same session without moving the expiry", async () => {
    const s = await newSession();
    const first = await watch(s);
    await first.socket?.next();
    const before = (await stored(s.sid)).entries.meta.expires;
    const second = await watch(s);
    expect(second.res.status).toBe(101);
    readyLeft(/** @type {string} */ (await second.socket?.next()));
    expect((await first.socket?.closed)?.code).toBe(4001);
    expect((await stored(s.sid)).entries.meta.expires).toBe(before);
  });

  it("refuses resume and create after ack with 410", async () => {
    const s = await newSession();
    const { socket } = await watch(s);
    await socket?.next();
    await post(s.sid, envelope());
    await socket?.next();
    socket?.send("ack");
    expect((await socket?.closed)?.code).toBe(1000);
    expect((await watch(s, "resume")).res.status).toBe(410);
    expect((await watch(s, "create")).res.status).toBe(410);
  });

  it("creates the session again under the same sid after the expiry; a socket of the old one changes nothing", async () => {
    const s = await newSession();
    const first = await watch(s);
    await first.socket?.next();
    // What the first socket carries: generation 1 and the first session's expiry.
    const old = { generation: 1, expires: (await stored(s.sid)).entries.meta.expires, sent: true };
    await changeMeta(s.sid, (meta) => ({ ...meta, expires: Date.now() - 1 }));
    await runDurableObjectAlarm(stub(s.sid));
    expect((await first.socket?.closed)?.code).toBe(4000);

    const again = await watch(s);
    expect(again.res.status).toBe(101);
    expect(readyLeft(/** @type {string} */ (await again.socket?.next()))).toBeGreaterThanOrEqual(590);
    const body = envelope();
    expect((await post(s.sid, body)).status).toBe(200);
    expect(sameBytes(/** @type {Uint8Array} */ (await again.socket?.next()), body)).toBe(true);
    const { entries } = await stored(s.sid);
    expect(entries.meta).toMatchObject({ state: "submitted", generation: 1 });
    expect(entries.meta.expires).toBeGreaterThan(old.expires);

    // A late `ack` from the old session's socket (same generation number, other expiry) changes nothing. Handed to
    // the object directly, since the runtime has closed that socket already.
    const code = await runInDurableObject(stub(s.sid), async (instance) => {
      let closed = 0;
      const ws = {
        deserializeAttachment: () => old,
        close: (/** @type {number} */ c) => { closed = c; },
        readyState: WebSocket.OPEN,
      };
      await /** @type {any} */ (instance).webSocketMessage(ws, "ack");
      return closed;
    });
    expect(code).toBe(4001);
    expect((await stored(s.sid)).entries.meta.state).toBe("submitted");
    again.socket?.send("ack");
    expect((await again.socket?.closed)?.code).toBe(1000);
  });

  it("answers resume after the expiry with 404", async () => {
    const s = await newSession();
    const { socket } = await watch(s);
    await socket?.next();
    await changeMeta(s.sid, (meta) => ({ ...meta, expires: Date.now() - 1 }));
    expect((await watch(s, "resume")).res.status).toBe(404);
    expect(await stored(s.sid)).toEqual({ entries: {}, alarm: null });
  });
});

describe("frames", () => {
  it("closes the old socket with 4001 when a newer one attaches, and sends the envelope to the new one", async () => {
    const s = await newSession();
    const first = await watch(s);
    await first.socket?.next();
    const body = envelope();
    expect((await post(s.sid, body)).status).toBe(200);
    expect(sameBytes(/** @type {Uint8Array} */ (await first.socket?.next()), body)).toBe(true);
    const second = await watch(s, "resume");
    await second.socket?.next();
    expect(sameBytes(/** @type {Uint8Array} */ (await second.socket?.next()), body)).toBe(true);
    expect((await first.socket?.closed)?.code).toBe(4001);
  });

  it("ignores a late ack or cancel on a replaced socket", async () => {
    const s = await newSession();
    const first = await watch(s);
    await first.socket?.next();
    await post(s.sid, envelope());
    await first.socket?.next();
    const second = await watch(s, "resume");
    await second.socket?.next();
    await second.socket?.next();
    // A frame from the replaced connection that was still on its way. The old socket may already be gone on
    // the client side, so the frame is handed to the object directly, as the runtime would.
    for (const frame of ["ack", "cancel"]) {
      const closedWith = await runInDurableObject(stub(s.sid), async (instance, state) => {
        const generation = state.storage.kv.get("meta").generation;
        let code = 0;
        const old = {
          deserializeAttachment: () => ({ generation: generation - 1, sent: true }),
          close: (/** @type {number} */ c) => { code = c; },
          readyState: WebSocket.OPEN,
        };
        await /** @type {any} */ (instance).webSocketMessage(old, frame);
        return code;
      });
      expect(closedWith).toBe(4001);
      const { entries } = await stored(s.sid);
      expect(entries.meta.state).toBe("submitted");
      expect(entries.envelope).toBeDefined();
    }
    // The current socket still works.
    second.socket?.send("ack");
    expect((await second.socket?.closed)?.code).toBe(1000);
    expect((await (await status(s.sid)).json()).state).toBe("delivered");
  });

  it("ignores a frame that a replaced socket still sends over a real connection", async () => {
    // The same as above without a stand-in socket. The runtime may drop a frame that arrives after the relay has
    // closed the socket; either way nothing changes.
    const s = await newSession();
    const first = await watch(s);
    await first.socket?.next();
    await post(s.sid, envelope());
    await first.socket?.next();
    const second = await watch(s, "resume");
    for (const frame of ["ack", "cancel"]) {
      try {
        first.socket?.send(frame);
      } catch {
        // already closed on this side
      }
    }
    expect((await first.socket?.closed)?.code).toBe(4001);
    await second.socket?.next();
    await second.socket?.next();
    await settle();
    const { entries } = await stored(s.sid);
    expect(entries.meta.state).toBe("submitted");
    expect(entries.envelope).toBeDefined();
    second.socket?.send("ack");
    expect((await second.socket?.closed)?.code).toBe(1000);
    expect((await (await status(s.sid)).json()).state).toBe("delivered");
  });

  it("closes with 4002 on an ack before any envelope, and keeps the session", async () => {
    const s = await newSession();
    const { socket } = await watch(s);
    await socket?.next();
    socket?.send("ack");
    expect((await socket?.closed)?.code).toBe(4002);
    expect((await (await status(s.sid)).json()).state).toBe("open");
  });

  it("closes with 4002 on an ack for an envelope that was not sent on this socket", async () => {
    const s = await newSession();
    const first = await watch(s);
    await first.socket?.next();
    first.socket?.ws.close(1000);
    await first.socket?.closed;
    expect((await post(s.sid, envelope())).status).toBe(202);
    // The stored envelope was sent to the first socket's successor only once it attached; an ack on a socket
    // that has not received it is a protocol error. Simulated through the object, since a real resume always
    // sends the stored envelope right after `ready`.
    const code = await runInDurableObject(stub(s.sid), async (instance, state) => {
      const { generation, expires } = state.storage.kv.get("meta");
      let closed = 0;
      const ws = {
        deserializeAttachment: () => ({ generation, expires, sent: false }),
        close: (/** @type {number} */ c) => { closed = c; },
        readyState: WebSocket.OPEN,
      };
      await /** @type {any} */ (instance).webSocketMessage(ws, "ack");
      return closed;
    });
    expect(code).toBe(4002);
    expect((await stored(s.sid)).entries.meta.state).toBe("submitted");
  });

  it("closes with 4002 on unknown, binary or oversized frames", async () => {
    for (const frame of ["hello", "ACK", "ack ", "", "x".repeat(65), randomBytes(3)]) {
      const s = await newSession();
      const { socket } = await watch(s);
      await socket?.next();
      socket?.send(frame);
      expect((await socket?.closed)?.code, String(frame)).toBe(4002);
      expect((await (await status(s.sid)).json()).state).toBe("open");
    }
  });
});

describe("token handling", () => {
  it("does not pass the Authorization header to the session object", async () => {
    const s = await newSession();
    /** @type {Array<{ url: string, headers: Array<[string, string]> }>} */
    const seen = [];
    const recording = {
      idFromName: (/** @type {string} */ name) => env.SESSIONS.idFromName(name),
      get: (/** @type {DurableObjectId} */ id) => {
        const real = env.SESSIONS.get(id);
        return {
          fetch: (/** @type {Request} */ request) => {
            seen.push({ url: request.url, headers: [...request.headers] });
            return real.fetch(request);
          },
        };
      },
    };
    const res = await worker.fetch(
      new Request(`https://relay.test/v1/sessions/${s.sid}/watch?mode=create`, {
        headers: { Upgrade: "websocket", Authorization: `Bearer ${s.tokenText}`, "CF-Connecting-IP": s.ip },
      }),
      /** @type {any} */ ({ SESSIONS: recording, PAGE_ORIGINS: env.PAGE_ORIGINS }),
    );
    expect(res.status).toBe(101);
    // The 101 answer carries the WebSocket, passed through unchanged.
    expect(res.webSocket).not.toBeNull();
    const socket = record(/** @type {WebSocket} */ (res.webSocket));
    readyLeft(/** @type {string} */ (await socket.next()));
    expect(seen).toHaveLength(1);
    const names = seen[0].headers.map(([name]) => name.toLowerCase());
    expect(names).not.toContain("authorization");
    expect(names).not.toContain("cf-connecting-ip");
    expect(seen[0].url).not.toContain(s.tokenText);
    // Nothing the object stored contains the token.
    const dump = JSON.stringify((await stored(s.sid)).entries);
    expect(dump).not.toContain(s.tokenText);
    expect(dump).not.toContain(encodeB64url(s.token).slice(0, 20));
  });
});
