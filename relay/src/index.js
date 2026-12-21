// @ts-check
// Front Worker of the setup relay: routing, validation, CORS, rate limits and the token check. Everything that
// needs state is passed to the session's Durable Object (session.js) in a new internal request that carries only
// what the object needs; the token is checked here and never passed on. Nothing is logged.
import {
  ENVELOPE_MAX,
  RETRY_AFTER_SECONDS,
  bearerToken,
  isCanonicalSid,
  pageOrigins,
  sidForToken,
} from "./protocol.js";

export { SetupSession } from "./session.js";

/**
 * @typedef {{ limit(options: { key: string }): Promise<{ success: boolean }> }} RateLimit
 * @typedef {{
 *   SESSIONS: DurableObjectNamespace,
 *   PAGE_ORIGINS?: string,
 *   LIMIT_WATCH?: RateLimit,
 *   LIMIT_POST?: RateLimit,
 *   LIMIT_STATUS?: RateLimit,
 * }} Env
 */

const SESSION_PATH = /^\/v1\/sessions\/([^/]*)(\/message|\/watch)?$/;
const INTERNAL = "https://session";

/**
 * Whether a request may go on. A missing binding means "allowed" (self-hosted relay, tests); a failing one
 * too: the per-session limits in the object still hold, and the relay should not go down with its limiter.
 * @param {RateLimit | undefined} binding
 * @param {string} key
 */
export async function allowed(binding, key) {
  if (!binding) return true;
  try {
    const { success } = await binding.limit({ key });
    return success;
  } catch {
    return true;
  }
}

/**
 * @param {number} status
 * @param {HeadersInit} [headers]
 */
function plain(status, headers) {
  return new Response(null, { status, headers });
}

/**
 * Adds the headers every answer carries, and the CORS headers for an allowed page origin.
 * @param {Response} response
 * @param {string | null} corsOrigin
 */
function finish(response, corsOrigin) {
  const out = new Response(response.body, response);
  out.headers.set("Cache-Control", "no-store");
  out.headers.set("X-Content-Type-Options", "nosniff");
  if (corsOrigin) {
    out.headers.set("Access-Control-Allow-Origin", corsOrigin);
    out.headers.append("Vary", "Origin");
    out.headers.set("Access-Control-Expose-Headers", "Retry-After");
  }
  return out;
}

function tooMany() {
  return plain(429, { "Retry-After": String(RETRY_AFTER_SECONDS) });
}

/**
 * @param {Env} env
 * @param {string} sid
 */
function session(env, sid) {
  return env.SESSIONS.get(env.SESSIONS.idFromName(sid));
}

export default {
  /**
   * @param {Request} request
   * @param {Env} env
   * @returns {Promise<Response>}
   */
  async fetch(request, env) {
    const url = new URL(request.url);
    const origin = request.headers.get("Origin");
    const match = SESSION_PATH.exec(url.pathname);
    const pageRoute = match !== null && match[2] !== "/watch";
    const corsOrigin = pageRoute && origin !== null && pageOrigins(env.PAGE_ORIGINS).has(origin) ? origin : null;
    try {
      const response = await route(request, env, url, match, origin, corsOrigin);
      // A 101 carries the WebSocket; a new Response would lose it, so it is passed on exactly as it came.
      return response.status === 101 ? response : finish(response, corsOrigin);
    } catch {
      return finish(plain(503), corsOrigin);
    }
  },
};

/**
 * @param {Request} request
 * @param {Env} env
 * @param {URL} url
 * @param {RegExpExecArray | null} match
 * @param {string | null} origin
 * @param {string | null} corsOrigin
 * @returns {Promise<Response>}
 */
async function route(request, env, url, match, origin, corsOrigin) {
  if (url.pathname === "/v1/health") {
    return request.method === "GET" ? new Response("ok") : plain(405, { Allow: "GET" });
  }
  if (!match) return plain(404);
  const [, sid, kind] = match;
  const ip = request.headers.get("CF-Connecting-IP") ?? "unknown";

  if (kind !== "/watch" && request.method === "OPTIONS") {
    if (!corsOrigin) return plain(403);
    return plain(204, {
      "Access-Control-Allow-Methods": "GET, POST",
      "Access-Control-Allow-Headers": "Content-Type",
      "Access-Control-Max-Age": "86400",
    });
  }
  if (!isCanonicalSid(sid)) return plain(404);

  if (kind === "/watch") {
    if (request.method !== "GET") return plain(405, { Allow: "GET" });
    const mode = url.searchParams.get("mode");
    if (mode !== "create" && mode !== "resume") return plain(400);
    if (request.headers.get("Upgrade")?.toLowerCase() !== "websocket") {
      return plain(426, { Upgrade: "websocket" });
    }
    // Browsers always send Origin on a WebSocket; the watch never does.
    if (origin !== null) return plain(403);
    const token = bearerToken(request.headers.get("Authorization"));
    if (!token || (await sidForToken(token)) !== sid) return plain(403);
    if (!(await allowed(env.LIMIT_WATCH, ip))) return tooMany();
    return session(env, sid).fetch(
      new Request(`${INTERNAL}/watch?mode=${mode}`, { headers: { Upgrade: "websocket" } }),
    );
  }

  if (kind === "/message") {
    if (request.method !== "POST") return plain(405, { Allow: "POST, OPTIONS" });
    if (!corsOrigin) return plain(403);
    const type = (request.headers.get("Content-Type") ?? "").split(";")[0].trim().toLowerCase();
    if (type !== "application/octet-stream") return plain(415);
    const length = request.headers.get("Content-Length");
    if (length !== null && !(Number(length) <= ENVELOPE_MAX)) return plain(413);
    if (!(await allowed(env.LIMIT_POST, ip))) return tooMany();
    return session(env, sid).fetch(
      new Request(`${INTERNAL}/message`, {
        method: "POST",
        headers: { "Content-Type": "application/octet-stream" },
        body: request.body,
      }),
    );
  }

  // status
  if (request.method !== "GET") return plain(405, { Allow: "GET, OPTIONS" });
  if (!corsOrigin) return plain(403);
  if (!(await allowed(env.LIMIT_STATUS, ip))) return tooMany();
  return session(env, sid).fetch(new Request(`${INTERNAL}/status`));
}
