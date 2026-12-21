// The page side: posting the envelope, retries, conflicts, races, sizes and cancel (PROTOCOL.md 1.5, 1.6).
import { env } from "cloudflare:workers";
import { describe, expect, it } from "vitest";
import worker from "../src/index.js";
import {
  ORIGIN, changeMeta, envelope, newSession, post, sameBytes, status, stored, watch,
} from "./helpers.js";

/** A request body the test hands over piece by piece, to act while the relay is still reading it. */
function slowBody() {
  const { readable, writable } = new TransformStream();
  const writer = writable.getWriter();
  return { body: readable, writer };
}

/** Gives the relay time to process what is in flight. */
const settle = () => new Promise((resolve) => setTimeout(resolve, 100));

describe("happy path", () => {
  it("delivers the envelope unchanged and keeps a tombstone after ack", async () => {
    const s = await newSession();
    const { socket } = await watch(s);
    await socket?.next();
    expect(await (await status(s.sid)).json()).toMatchObject({ state: "open" });

    const body = envelope();
    const res = await post(s.sid, body);
    expect(res.status).toBe(200);
    expect(await res.json()).toEqual({ pushed: true });
    expect(sameBytes(/** @type {Uint8Array} */ (await socket?.next()), body)).toBe(true);
    expect(await (await status(s.sid)).json()).toMatchObject({ state: "submitted" });

    socket?.send("ack");
    expect((await socket?.closed)?.code).toBe(1000);
    const { entries, alarm } = await stored(s.sid);
    expect(Object.keys(entries)).toEqual(["meta"]);
    expect(entries.meta.state).toBe("delivered");
    expect(alarm).toBe(entries.meta.expires);

    // The identical bytes again (a retry after a lost answer): the same kind of answer.
    const again = await post(s.sid, body);
    expect(again.status).toBe(200);
    expect(await again.json()).toEqual({ pushed: true });
    // A different message: refused.
    expect((await post(s.sid, envelope(9))).status).toBe(409);

    const st = await (await status(s.sid)).json();
    expect(st.state).toBe("delivered");
    expect(st.expiresIn).toBeGreaterThan(0);
    expect(st.expiresIn).toBeLessThanOrEqual(600);
    // The watch got exactly one envelope.
    expect(socket?.frames.filter((f) => typeof f !== "string")).toHaveLength(1);
  });

  it("answers a POST to a session that was never opened with 404 and stores nothing", async () => {
    const s = await newSession();
    expect((await post(s.sid, envelope())).status).toBe(404);
    expect((await status(s.sid)).status).toBe(404);
    expect(await stored(s.sid)).toEqual({ entries: {}, alarm: null });
  });
});

describe("store and forward", () => {
  it("keeps the envelope while the watch is away and sends it on resume", async () => {
    const s = await newSession();
    const first = await watch(s);
    await first.socket?.next();
    first.socket?.ws.close(1000);
    await first.socket?.closed;

    const body = envelope();
    const res = await post(s.sid, body);
    expect(res.status).toBe(202);
    expect(await res.json()).toEqual({ pushed: false });
    // A retry while the watch is still away gets the same answer.
    expect((await post(s.sid, body)).status).toBe(202);

    const { res: resumed, socket } = await watch(s, "resume");
    expect(resumed.status).toBe(101);
    const ready = /** @type {string} */ (await socket?.next());
    expect(ready).toMatch(/^ready \d+$/);
    expect(sameBytes(/** @type {Uint8Array} */ (await socket?.next()), body)).toBe(true);
    // Now the retry finds a socket that has the envelope.
    expect((await post(s.sid, body)).status).toBe(200);
    await settle();
    expect(socket?.frames.filter((f) => typeof f !== "string")).toHaveLength(1);
  });
});

describe("races", () => {
  it("lets exactly one of two parallel different messages win", async () => {
    const s = await newSession();
    const { socket } = await watch(s);
    await socket?.next();
    const [a, b] = await Promise.all([post(s.sid, envelope(1)), post(s.sid, envelope(2))]);
    expect([a.status, b.status].sort()).toEqual([200, 409]);
    await settle();
    expect(socket?.frames.filter((f) => typeof f !== "string")).toHaveLength(1);
  });

  it("accepts two parallel identical messages and delivers one envelope", async () => {
    const s = await newSession();
    const { socket } = await watch(s);
    await socket?.next();
    const body = envelope();
    const [a, b] = await Promise.all([post(s.sid, body), post(s.sid, body)]);
    expect([a.status, b.status]).toEqual([200, 200]);
    await settle();
    expect(socket?.frames.filter((f) => typeof f !== "string")).toHaveLength(1);
  });

  it("stores nothing when the watch cancels while the body is still arriving", async () => {
    const s = await newSession();
    const { socket } = await watch(s);
    await socket?.next();
    const body = envelope();
    const slow = slowBody();
    const pending = post(s.sid, slow.body);
    await slow.writer.write(body.subarray(0, 1000));
    await settle();
    socket?.send("cancel");
    expect((await socket?.closed)?.code).toBe(1000);
    await slow.writer.write(body.subarray(1000));
    await slow.writer.close();
    expect((await pending).status).toBe(410);
    const { entries } = await stored(s.sid);
    expect(entries.envelope).toBeUndefined();
    expect(entries.meta.state).toBe("cancelled");
  });

  it("stores nothing when the session expires while the body is still arriving", async () => {
    const s = await newSession();
    const { socket } = await watch(s);
    await socket?.next();
    const body = envelope();
    const slow = slowBody();
    const pending = post(s.sid, slow.body);
    await slow.writer.write(body.subarray(0, 1000));
    await settle();
    await changeMeta(s.sid, (meta) => ({ ...meta, expires: Date.now() - 1 }));
    await slow.writer.write(body.subarray(1000));
    await slow.writer.close();
    expect((await pending).status).toBe(404);
    expect(await stored(s.sid)).toEqual({ entries: {}, alarm: null });
    expect((await socket?.closed)?.code).toBe(4000);
  });
});

describe("sizes and types", () => {
  it("accepts 1 and 4096 bytes", async () => {
    for (const size of [1, 4096]) {
      const s = await newSession();
      const { socket } = await watch(s);
      await socket?.next();
      const body = envelope(3, size);
      expect((await post(s.sid, body)).status).toBe(200);
      expect(sameBytes(/** @type {Uint8Array} */ (await socket?.next()), body)).toBe(true);
    }
  });

  it("refuses 4097 bytes with Content-Length", async () => {
    const s = await newSession();
    const { socket } = await watch(s);
    await socket?.next();
    expect((await post(s.sid, new Uint8Array(4097))).status).toBe(413);
    expect((await stored(s.sid)).entries.envelope).toBeUndefined();
  });

  it("refuses 4097 bytes without Content-Length", async () => {
    const s = await newSession();
    const { socket } = await watch(s);
    await socket?.next();
    const slow = slowBody();
    const pending = post(s.sid, slow.body);
    await slow.writer.write(new Uint8Array(4000));
    await slow.writer.write(new Uint8Array(97));
    await slow.writer.close().catch(() => {});
    expect((await pending).status).toBe(413);
    expect((await stored(s.sid)).entries.envelope).toBeUndefined();
    expect((await (await status(s.sid)).json()).state).toBe("open");
  });

  it("refuses a body far beyond the cap without reading all of it", async () => {
    const s = await newSession();
    const { socket } = await watch(s);
    await socket?.next();
    const slow = slowBody();
    const pending = post(s.sid, slow.body);
    // Written without waiting: the relay stops reading after the cap, so later writes may never complete.
    for (let i = 0; i < 64; i++) slow.writer.write(new Uint8Array(1024)).catch(() => {});
    expect((await pending).status).toBe(413);
    expect((await stored(s.sid)).entries.envelope).toBeUndefined();
  });

  it("refuses a Content-Length above the cap before the body reaches the session object", async () => {
    const s = await newSession();
    const untouchable = { idFromName() { throw new Error("object touched"); }, get() { throw new Error("object touched"); } };
    const request = new Request(`https://relay.test/v1/sessions/${s.sid}/message`, {
      method: "POST",
      body: new Uint8Array(5000),
      headers: { Origin: ORIGIN, "Content-Type": "application/octet-stream", "Content-Length": "5000" },
    });
    const res = await worker.fetch(request, /** @type {any} */ ({ SESSIONS: untouchable, PAGE_ORIGINS: env.PAGE_ORIGINS }));
    expect(res.status).toBe(413);
  });

  it("does not trust a Content-Length that is smaller than the body", async () => {
    const s = await newSession();
    const { socket } = await watch(s);
    await socket?.next();
    // Claims 100 bytes, sends 5000. The runtime may refuse such a request itself; in no case is anything stored.
    const slow = slowBody();
    const pending = post(s.sid, slow.body, { headers: { "Content-Length": "100" } });
    for (let i = 0; i < 5; i++) slow.writer.write(new Uint8Array(1000)).catch(() => {});
    slow.writer.close().catch(() => {});
    const res = await pending.catch(() => null);
    if (res) expect([400, 413]).toContain(res.status);
    expect((await stored(s.sid)).entries.envelope).toBeUndefined();
  });

  it("refuses an empty body with 400", async () => {
    const s = await newSession();
    const { socket } = await watch(s);
    await socket?.next();
    expect((await post(s.sid, new Uint8Array(0))).status).toBe(400);
    expect((await post(s.sid, null)).status).toBe(400);
    expect((await (await status(s.sid)).json()).state).toBe("open");
  });

  it("refuses other content types with 415", async () => {
    const s = await newSession();
    const { socket } = await watch(s);
    await socket?.next();
    for (const type of [null, "text/plain", "application/json", "multipart/form-data", "application/x-www-form-urlencoded"]) {
      expect((await post(s.sid, envelope(), { type })).status, String(type)).toBe(415);
    }
    expect((await post(s.sid, envelope(), { type: "Application/Octet-Stream; charset=binary" })).status).toBe(200);
  });
});

describe("cancel", () => {
  it("closes the session; a later POST gets 410", async () => {
    const s = await newSession();
    const { socket } = await watch(s);
    await socket?.next();
    socket?.send("cancel");
    expect((await socket?.closed)?.code).toBe(1000);
    expect((await post(s.sid, envelope())).status).toBe(410);
    expect((await (await status(s.sid)).json()).state).toBe("cancelled");
  });

  it("deletes a stored envelope; a retry of the same bytes gets 410", async () => {
    const s = await newSession();
    const { socket } = await watch(s);
    await socket?.next();
    const body = envelope();
    await post(s.sid, body);
    await socket?.next();
    socket?.send("cancel");
    await socket?.closed;
    const { entries } = await stored(s.sid);
    expect(Object.keys(entries)).toEqual(["meta"]);
    expect((await post(s.sid, body)).status).toBe(410);
    expect((await watch(s, "resume")).res.status).toBe(410);
  });
});
