// The page side: posting the envelope, retries, conflicts, races, sizes, slow bodies and cancel (PROTOCOL.md,
// sections 5.2 and 6).
import { env } from "cloudflare:workers";
import { runInDurableObject } from "cloudflare:test";
import { describe, expect, it, vi } from "vitest";
import worker from "../src/index.js";
import { BODY_TIMEOUT_MS } from "../src/protocol.js";
import {
  ORIGIN, changeMeta, envelope, newSession, post, sameBytes, status, stored, stub, watch,
} from "./helpers.js";

/** A request body the test hands over piece by piece, to act while the relay is still reading it. */
function slowBody() {
  const { readable, writable } = new TransformStream();
  const writer = writable.getWriter();
  return { body: readable, writer };
}

/** Gives the relay time to process what is in flight. */
const settle = () => new Promise((resolve) => setTimeout(resolve, 100));

const untouchable = { idFromName() { throw new Error("object touched"); }, get() { throw new Error("object touched"); } };

/**
 * A POST of `body` with the page's headers, for calling the Worker's `fetch` directly with a hand-made `env`.
 * @param {string} sid
 * @param {BodyInit} body
 * @param {Record<string, string>} [extra]
 */
function postRequest(sid, body, extra = {}) {
  return new Request(`https://relay.test/v1/sessions/${sid}/message`, {
    method: "POST",
    body,
    headers: { Origin: ORIGIN, "Content-Type": "application/octet-stream", ...extra },
  });
}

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

  it("sends the envelope on an identical retry to a current socket that has not had it", async () => {
    const s = await newSession();
    const { socket } = await watch(s);
    await socket?.next();
    const body = envelope();
    expect((await post(s.sid, body)).status).toBe(200);
    expect(sameBytes(/** @type {Uint8Array} */ (await socket?.next()), body)).toBe(true);
    // Simulated: the current socket's record says the envelope has not been written to it.
    await runInDurableObject(stub(s.sid), (_instance, state) => {
      for (const ws of state.getWebSockets()) ws.serializeAttachment({ ...ws.deserializeAttachment(), sent: false });
    });
    const retry = await post(s.sid, body);
    expect(retry.status).toBe(200);
    expect(await retry.json()).toEqual({ pushed: true });
    expect(sameBytes(/** @type {Uint8Array} */ (await socket?.next()), body)).toBe(true);
    // Once written, a further retry does not write it again.
    expect((await post(s.sid, body)).status).toBe(200);
    await settle();
    expect(socket?.frames.filter((f) => typeof f !== "string")).toHaveLength(2);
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
    const request = postRequest(s.sid, new Uint8Array(5000), { "Content-Length": "5000" });
    const res = await worker.fetch(request, /** @type {any} */ ({ SESSIONS: untouchable, PAGE_ORIGINS: env.PAGE_ORIGINS }));
    expect(res.status).toBe(413);
  });

  it("refuses more than 4096 bytes whatever Content-Length says, and stores nothing", async () => {
    const s = await newSession();
    const { socket } = await watch(s);
    await socket?.next();
    // No header, a header that claims less than is sent, and one that claims exactly the cap. The Worker's fetch
    // is called directly so that the header arrives as sent (a runtime in front of it might refuse it earlier).
    for (const length of [null, "100", "4096"]) {
      const chunks = [new Uint8Array(3000), new Uint8Array(2000)];
      const body = new ReadableStream({
        pull(controller) {
          const chunk = chunks.shift();
          if (chunk) controller.enqueue(chunk);
          else controller.close();
        },
      });
      const res = await worker.fetch(
        postRequest(s.sid, body, length === null ? {} : { "Content-Length": length }),
        /** @type {any} */ ({ SESSIONS: env.SESSIONS, PAGE_ORIGINS: env.PAGE_ORIGINS }),
      );
      expect(res.status, String(length)).toBe(413);
      expect(res.headers.get("Access-Control-Allow-Origin")).toBe(ORIGIN);
    }
    const { entries } = await stored(s.sid);
    expect(entries.envelope).toBeUndefined();
    expect(entries.meta.state).toBe("open");
  });

  it("refuses an oversized or empty body in the session object too", async () => {
    const s = await newSession();
    const { socket } = await watch(s);
    await socket?.next();
    // Straight to the object, past the front Worker's checks.
    const direct = (/** @type {Uint8Array} */ body) =>
      stub(s.sid).fetch(new Request("https://session/message", { method: "POST", body }));
    expect((await direct(new Uint8Array(4097))).status).toBe(413);
    expect((await direct(new Uint8Array(0))).status).toBe(400);
    const { entries } = await stored(s.sid);
    expect(entries.envelope).toBeUndefined();
    expect(entries.meta.state).toBe("open");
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

describe("slow bodies", () => {
  it("involves the session object only once the whole body has arrived", async () => {
    const s = await newSession();
    const { socket } = await watch(s);
    await socket?.next();
    /** @type {Request[]} */
    const seen = [];
    const recording = {
      idFromName: (/** @type {string} */ name) => env.SESSIONS.idFromName(name),
      get: (/** @type {DurableObjectId} */ id) => {
        const real = env.SESSIONS.get(id);
        return { fetch: (/** @type {Request} */ request) => (seen.push(request), real.fetch(request)) };
      },
    };
    const body = envelope();
    const slow = slowBody();
    const pending = worker.fetch(
      postRequest(s.sid, slow.body),
      /** @type {any} */ ({ SESSIONS: recording, PAGE_ORIGINS: env.PAGE_ORIGINS }),
    );
    await slow.writer.write(body.subarray(0, 1000));
    await settle();
    expect(seen).toHaveLength(0);
    await slow.writer.write(body.subarray(1000));
    await slow.writer.close();
    expect((await pending).status).toBe(200);
    expect(seen).toHaveLength(1);
    expect(sameBytes(/** @type {Uint8Array} */ (await socket?.next()), body)).toBe(true);
  });

  it("answers 408 when the body stalls, without involving the session object", async () => {
    const s = await newSession();
    const slow = slowBody();
    vi.useFakeTimers({ toFake: ["setTimeout", "clearTimeout"] });
    try {
      const pending = worker.fetch(
        postRequest(s.sid, slow.body),
        /** @type {any} */ ({ SESSIONS: untouchable, PAGE_ORIGINS: env.PAGE_ORIGINS }),
      );
      let answered = false;
      pending.then(() => (answered = true), () => (answered = true));
      await slow.writer.write(new Uint8Array(1000));
      await vi.advanceTimersByTimeAsync(BODY_TIMEOUT_MS - 1);
      expect(answered).toBe(false);
      await vi.advanceTimersByTimeAsync(1);
      const res = await pending;
      expect(res.status).toBe(408);
      expect(res.headers.get("Access-Control-Allow-Origin")).toBe(ORIGIN);
    } finally {
      vi.useRealTimers();
    }
    expect(await stored(s.sid)).toEqual({ entries: {}, alarm: null });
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
