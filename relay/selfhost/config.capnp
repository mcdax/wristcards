# The relay on workerd, the open-source Workers runtime, without a Cloudflare account (README.md in this directory).
# Counterpart of ../wrangler.jsonc: the same code and the same compatibility date (checked by smoke.mjs).
using Workerd = import "/workerd/workerd.capnp";

const config :Workerd.Config = (
  services = [
    (name = "relay", worker = .relay),
    # The relay never calls out, so its fetch() reaches nothing.
    (name = "nowhere", network = (allow = [])),
    # A tmpfs, so that nothing reaches a disk (README.md). The image has no such directory: without the mount the
    # relay does not start.
    (name = "sessions", disk = (path = "/sessions", writable = true)),
  ],
  sockets = [(name = "http", address = "*:8080", http = (), service = "relay")],
);

const relay :Workerd.Worker = (
  modules = [
    (name = "index.js", esModule = embed "../src/index.js"),
    (name = "session.js", esModule = embed "../src/session.js"),
    (name = "protocol.js", esModule = embed "../src/protocol.js"),
  ],
  compatibilityDate = "2026-12-01",
  globalOutbound = "nowhere",
  bindings = [
    (name = "SESSIONS", durableObjectNamespace = "SetupSession"),
    # Space-separated exact page origins; the image sets the default.
    (name = "PAGE_ORIGINS", fromEnvironment = "PAGE_ORIGINS"),
    # No rate-limit bindings and no REQUIRE_LIMITS here: the reverse proxy limits (README.md).
  ],
  # The key must be unique among the namespaces of this process and is not a secret.
  durableObjectNamespaces = [(className = "SetupSession", uniqueKey = "wristcards-setup-session", enableSql = true)],
  # Not `inMemory`: objects stored that way have no SQLite, which session.js needs (ctx.storage.kv).
  durableObjectStorage = (localDisk = "sessions"),
);
