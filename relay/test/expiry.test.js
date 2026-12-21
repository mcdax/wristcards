// Expiry: the alarm, a late alarm, an early alarm and a failing alarm handler (PROTOCOL.md, section 6).
import { runDurableObjectAlarm, runInDurableObject } from "cloudflare:test";
import { describe, expect, it } from "vitest";
import {
  changeMeta, envelope, newSession, post, status, stored, stub, watch,
} from "./helpers.js";

describe("expiry", () => {
  it("closes the socket with 4000 and leaves no key and no alarm", async () => {
    const s = await newSession();
    const { socket } = await watch(s);
    await socket?.next();
    await post(s.sid, envelope());
    await socket?.next();
    await changeMeta(s.sid, (meta) => ({ ...meta, expires: Date.now() - 1 }));
    expect(await runDurableObjectAlarm(stub(s.sid))).toBe(true);
    expect((await socket?.closed)?.code).toBe(4000);
    expect(await stored(s.sid)).toEqual({ entries: {}, alarm: null });
    expect((await status(s.sid)).status).toBe(404);
    expect((await post(s.sid, envelope())).status).toBe(404);
  });

  it("removes a tombstone at the expiry", async () => {
    const s = await newSession();
    const { socket } = await watch(s);
    await socket?.next();
    socket?.send("cancel");
    await socket?.closed;
    await changeMeta(s.sid, (meta) => ({ ...meta, expires: Date.now() - 1 }));
    await runDurableObjectAlarm(stub(s.sid));
    expect(await stored(s.sid)).toEqual({ entries: {}, alarm: null });
  });

  it("cleans up on the next request when the alarm is late", async () => {
    const s = await newSession();
    const { socket } = await watch(s);
    await socket?.next();
    await post(s.sid, envelope());
    await changeMeta(s.sid, (meta) => ({ ...meta, expires: Date.now() - 1 }));
    expect((await stored(s.sid)).alarm).not.toBeNull();
    expect((await status(s.sid)).status).toBe(404);
    expect((await socket?.closed)?.code).toBe(4000);
    // The alarm had not run yet, so this shows that deleteAll() also removes the alarm at this compatibility date;
    // no separate deleteAlarm() is needed. (After an alarm has run, it is gone anyway.)
    expect(await stored(s.sid)).toEqual({ entries: {}, alarm: null });
  });

  it("waits for the real expiry when the alarm comes early", async () => {
    const s = await newSession();
    const { socket } = await watch(s);
    await socket?.next();
    const { entries } = await stored(s.sid);
    await runInDurableObject(stub(s.sid), (instance) => /** @type {any} */ (instance).alarm());
    const after = await stored(s.sid);
    expect(after.entries).toEqual(entries);
    expect(after.alarm).toBe(entries.meta.expires);
    expect((await (await status(s.sid)).json()).state).toBe("open");
  });

  it("re-arms itself one minute later when the handler fails", async () => {
    const s = await newSession();
    const { socket } = await watch(s);
    await socket?.next();
    await changeMeta(s.sid, (meta) => ({ ...meta, expires: Date.now() - 1 }));
    const alarm = await runInDurableObject(stub(s.sid), async (instance, state) => {
      const object = /** @type {any} */ (instance);
      const expire = object.expire;
      object.expire = async () => {
        throw new Error("storage unavailable");
      };
      try {
        const before = Date.now();
        await object.alarm();
        return { at: await state.storage.getAlarm(), before };
      } finally {
        object.expire = expire;
      }
    });
    expect(alarm.at).toBeGreaterThanOrEqual(alarm.before + 60_000);
    expect(alarm.at).toBeLessThan(alarm.before + 70_000);
    // The retry then cleans up.
    expect(await runDurableObjectAlarm(stub(s.sid))).toBe(true);
    expect(await stored(s.sid)).toEqual({ entries: {}, alarm: null });
  });
});
