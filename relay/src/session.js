// @ts-check
// One setup session: holds at most one envelope for at most SESSION_SECONDS and hands it to the watch socket.
// Reached only through the front Worker (index.js), which has already checked the sid, the token, the origin
// and the rate limits, and has read the whole POST body. The object never sees a token. State lives in storage
// only (the object hibernates).
import { DurableObject } from "cloudflare:workers";
import {
  ALARM_RETRY_MS,
  CLOSE_DONE,
  CLOSE_EXPIRED,
  CLOSE_PROTOCOL,
  CLOSE_REPLACED,
  ENVELOPE_MAX,
  FRAME_MAX,
  SESSION_SECONDS,
  readCapped,
  secondsLeft,
  sha256Hex,
} from "./protocol.js";

/**
 * @typedef {"open" | "submitted" | "delivered" | "cancelled"} State
 * @typedef {{ state: State, expires: number, generation: number, digest?: string }} Meta
 * @typedef {{ generation: number, expires: number, sent: boolean }} Attachment
 */

const META = "meta";
const ENVELOPE = "envelope";

/** @param {number} status @param {unknown} [json] */
function reply(status, json) {
  return json === undefined
    ? new Response(null, { status })
    : new Response(JSON.stringify(json), { status, headers: { "Content-Type": "application/json" } });
}

export class SetupSession extends DurableObject {
  /** @returns {Meta | undefined} */
  meta() {
    return this.ctx.storage.kv.get(META);
  }

  /**
   * The session as it is now: expired sessions are cleaned up here as well, in case the alarm is late.
   * @returns {Promise<Meta | undefined>}
   */
  async current() {
    const meta = this.meta();
    if (meta && Date.now() >= meta.expires) {
      await this.expire();
      return undefined;
    }
    return meta;
  }

  /** Closes every socket with 4000 and deletes everything, the alarm included. */
  async expire() {
    for (const ws of this.ctx.getWebSockets()) closeQuietly(ws, CLOSE_EXPIRED, "expired");
    await this.ctx.storage.deleteAll();
  }

  /** @param {Request} request */
  async fetch(request) {
    const url = new URL(request.url);
    switch (url.pathname) {
      case "/watch":
        return this.watch(url.searchParams.get("mode"));
      case "/message":
        return this.message(request);
      case "/status":
        return this.status();
      default:
        return reply(404);
    }
  }

  /** @param {string | null} mode */
  async watch(mode) {
    const found = await this.current();
    if (!found && mode !== "create") return reply(404);
    if (found && (found.state === "delivered" || found.state === "cancelled")) return reply(410);

    // Attach: a newer socket replaces every older one. A new session is written once, with its first socket.
    /** @type {Meta} */
    const meta = found
      ? { ...found, generation: found.generation + 1 }
      : { state: "open", expires: Date.now() + SESSION_SECONDS * 1000, generation: 1 };
    this.ctx.storage.kv.put(META, meta);
    if (!found) await this.ctx.storage.setAlarm(meta.expires);
    for (const old of this.ctx.getWebSockets()) closeQuietly(old, CLOSE_REPLACED, "replaced");

    const [client, server] = Object.values(new WebSocketPair());
    this.ctx.acceptWebSocket(server);
    /** @type {Attachment} */
    const attachment = { generation: meta.generation, expires: meta.expires, sent: false };
    server.send(`ready ${Math.max(1, secondsLeft(meta.expires, Date.now()))}`);
    const envelope = this.ctx.storage.kv.get(ENVELOPE);
    if (meta.state === "submitted" && envelope) {
      server.send(/** @type {Uint8Array} */ (envelope));
      attachment.sent = true;
    }
    server.serializeAttachment(attachment);
    return new Response(null, { status: 101, webSocket: client });
  }

  /** @param {Request} request */
  async message(request) {
    // The body first, with a hard cap. The front Worker has read and checked it already (with a deadline, so a
    // slow upload never keeps this object busy); the object does not rely on that. Content-Length is not trusted.
    const body = await readCapped(request.body, ENVELOPE_MAX);
    if (typeof body === "string") return reply(413);
    if (body.length === 0) return reply(400);
    const digest = await sha256Hex(body);

    // From here on no `await` until the decision is written: two POSTs, a cancel or the alarm cannot slip in
    // between the check and the write, so the first message wins.
    const meta = this.meta();
    if (!meta || Date.now() >= meta.expires) {
      if (meta) await this.expire(); // the alarm is late; the decision is already made
      return reply(404);
    }
    if (meta.state === "cancelled") return reply(410);
    if (meta.state === "submitted" || meta.state === "delivered") {
      if (meta.digest !== digest) return reply(409);
      // The identical bytes again. A current socket that has not had them yet gets them now.
      const pushed = meta.state === "delivered" || this.sentOnCurrentSocket(meta) || this.push(meta, body);
      return reply(pushed ? 200 : 202, { pushed });
    }
    // open
    this.ctx.storage.kv.put(ENVELOPE, body);
    this.ctx.storage.kv.put(META, { ...meta, state: "submitted", digest });
    const pushed = this.push(meta, body);
    return reply(pushed ? 200 : 202, { pushed });
  }

  async status() {
    const meta = await this.current();
    if (!meta) return reply(404);
    return reply(200, { state: meta.state, expiresIn: secondsLeft(meta.expires, Date.now()) });
  }

  /**
   * Writes the envelope to the current socket, if there is one.
   * @param {Meta} meta
   * @param {Uint8Array} envelope
   */
  push(meta, envelope) {
    for (const ws of this.ctx.getWebSockets()) {
      /** @type {Attachment | null} */
      const a = ws.deserializeAttachment();
      if (!isCurrent(a, meta) || ws.readyState !== WebSocket.OPEN) continue;
      try {
        ws.send(envelope);
      } catch {
        return false;
      }
      ws.serializeAttachment({ ...a, sent: true });
      return true;
    }
    return false;
  }

  /** @param {Meta} meta */
  sentOnCurrentSocket(meta) {
    return this.ctx.getWebSockets().some((ws) => {
      /** @type {Attachment | null} */
      const a = ws.deserializeAttachment();
      return isCurrent(a, meta) && a.sent && ws.readyState === WebSocket.OPEN;
    });
  }

  /**
   * @param {WebSocket} ws
   * @param {string | ArrayBuffer} message
   */
  async webSocketMessage(ws, message) {
    /** @type {Attachment | null} */
    const a = ws.deserializeAttachment();
    const meta = await this.current();
    // A frame from a replaced socket (or after the session ended) must not change anything.
    if (!meta || !isCurrent(a, meta)) {
      closeQuietly(ws, meta ? CLOSE_REPLACED : CLOSE_EXPIRED, meta ? "replaced" : "expired");
      return;
    }
    if (typeof message !== "string" || message.length > FRAME_MAX) {
      closeQuietly(ws, CLOSE_PROTOCOL, "protocol error");
      return;
    }
    if (message === "ack" && meta.state === "submitted" && a.sent) {
      this.ctx.storage.kv.delete(ENVELOPE);
      this.ctx.storage.kv.put(META, { ...meta, state: "delivered" });
      closeQuietly(ws, CLOSE_DONE, "done");
    } else if (message === "cancel" && (meta.state === "open" || meta.state === "submitted")) {
      this.ctx.storage.kv.delete(ENVELOPE);
      this.ctx.storage.kv.put(META, { ...meta, state: "cancelled" });
      closeQuietly(ws, CLOSE_DONE, "done");
    } else {
      closeQuietly(ws, CLOSE_PROTOCOL, "protocol error");
    }
  }

  /** @param {WebSocket} ws */
  async webSocketClose(ws) {
    closeQuietly(ws, CLOSE_DONE, "");
  }

  /** @param {WebSocket} ws */
  async webSocketError(ws) {
    closeQuietly(ws, CLOSE_DONE, "");
  }

  async alarm() {
    try {
      const meta = this.meta();
      if (meta && Date.now() < meta.expires) {
        await this.ctx.storage.setAlarm(meta.expires); // early alarm: wait for the real expiry
        return;
      }
      await this.expire();
    } catch {
      // The platform retries a failed alarm only a few times; re-arm instead of relying on that.
      await this.ctx.storage.setAlarm(Date.now() + ALARM_RETRY_MS);
    }
  }
}

/**
 * Whether a socket is the session's current one. The generation alone is not enough: a session created again
 * under the same sid after its expiry counts from 1 again, but has another expiry.
 * @param {Attachment | null} a
 * @param {Meta} meta
 * @returns {a is Attachment}
 */
function isCurrent(a, meta) {
  return a !== null && a.generation === meta.generation && a.expires === meta.expires;
}

/**
 * @param {WebSocket} ws
 * @param {number} code
 * @param {string} reason
 */
function closeQuietly(ws, code, reason) {
  try {
    ws.close(code, reason);
  } catch {
    // already closing or closed
  }
}
