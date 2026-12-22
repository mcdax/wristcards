// @ts-check
// The page: takes the code out of the address bar, asks whether it can still be used, and only then shows the form.
// All texts come from strings.js; nothing from the address or from an answer is ever put into the page.
import { RELAYS } from "./config.js";
import { checkFields, importKey, parseFragment, relayFor, seal, status, submit } from "./protocol.js";
import { pickLocale, STRINGS } from "./strings.js";

// First thing: clean the address bar. The code goes straight to open(), which runs once this file has been evaluated;
// no variable keeps it, because it contains the key.
Promise.resolve(takeFragment()).then(open);

const locale = pickLocale(navigator.languages ?? [navigator.language]);
const text = STRINGS[locale];

/** @template {HTMLElement} T @param {string} id @returns {T} */
const byId = (id) => /** @type {T} */ (document.getElementById(id));
const form = /** @type {HTMLFormElement} */ (byId("form"));
const inputs = {
  server: /** @type {HTMLInputElement} */ (byId("server")),
  user: /** @type {HTMLInputElement} */ (byId("username")),
  password: /** @type {HTMLInputElement} */ (byId("password")),
};
const eye = byId("eye");
const send = /** @type {HTMLButtonElement} */ (byId("send"));

/** Title and text of every state that ends the setup or never starts it. @type {Record<string, [string, string]>} */
const MESSAGES = {
  "sent": [text.sentTitle, text.sentText],
  "sent-away": [text.sentTitle, text.sentAwayText],
  "no-code": [text.noCodeTitle, `${text.noCodeStep1}\n${text.noCodeStep2}`],
  "gone": [text.goneTitle, text.newCode],
  "cancelled": [text.cancelledTitle, text.newCode],
  "used": [text.usedTitle, text.usedText],
  "busy": [text.busyTitle, text.busyText],
  "unavailable": [text.unavailableTitle, text.unavailableText],
  "update": [text.updateTitle, text.updateText],
};

/**
 * The code in use while the form is shown; null before and after.
 * @type {{ relay: string, sid: string, key: CryptoKey, deadline: number, timer: number,
 *          envelope: Uint8Array<ArrayBuffer> | null, sending: boolean, failed: boolean, abort: AbortController } | null}
 */
let session = null;
/** Counts the codes opened in this tab, so that a late answer for an older one changes nothing. */
let opened = 0;

function takeFragment() {
  const { hash } = location;
  history.replaceState(null, "", location.pathname);
  return hash;
}

/** @param {string} state */
function show(state) {
  document.body.dataset.state = state;
  byId("loading").hidden = state !== "loading";
  byId("setup").hidden = state !== "form";
  const message = MESSAGES[state];
  byId("message").hidden = !message;
  if (message) {
    byId("message-title").textContent = message[0];
    byId("message-text").textContent = message[1];
  }
  if (state !== "loading") byId(message ? "message-title" : "setup-title").focus();
}

/** Drops the key, the sealed message and everything typed, and stops a request that is still sending it. */
function clear() {
  if (session) {
    clearTimeout(session.timer);
    session.abort.abort();
    session = null;
  }
  for (const input of Object.values(inputs)) input.value = "";
  showPassword(false);
  showProblems({});
  updateWarning();
  byId("form-problem").textContent = "";
  setSending(false);
}

/** @param {string} state */
function finish(state) {
  clear();
  show(state);
}

/** @param {boolean} sending */
function setSending(sending) {
  if (session) session.sending = sending;
  send.disabled = sending;
  // Not disabled: that would drop the focus and confuse password managers.
  for (const input of Object.values(inputs)) input.readOnly = sending;
  send.textContent = sending ? text.sending : text.send;
}

/** @param {boolean} visible */
function showPassword(visible) {
  inputs.password.type = visible ? "text" : "password";
  eye.setAttribute("aria-pressed", String(visible));
  eye.setAttribute("aria-label", visible ? text.hidePassword : text.showPassword);
}

function updateWarning() {
  byId("server-warning").textContent = /^\s*http:\/\//i.test(inputs.server.value) ? text.notEncrypted : "";
}

/** @param {ReturnType<typeof checkFields>} problems */
function showProblems(problems) {
  for (const name of /** @type {const} */ (["server", "user", "password"])) {
    const problem = problems[name];
    byId(`${name}-problem`).textContent = problem ? text[problem] : "";
    if (problem) inputs[name].setAttribute("aria-invalid", "true");
    else inputs[name].removeAttribute("aria-invalid");
  }
}

function expireIfDue() {
  if (!session || session.sending) return;
  const left = session.deadline - Date.now();
  if (left <= 0) return finish("gone");
  // A timer can also fire a moment early.
  clearTimeout(session.timer);
  session.timer = setTimeout(expireIfDue, left);
}

/** @param {string} hash */
async function start(hash) {
  clear();
  const current = ++opened;
  const fragment = parseFragment(hash);
  if (fragment === "invalid") return show("no-code");
  if (fragment === "update") return show("update");
  const relay = relayFor(RELAYS, fragment.rid);
  if (relay === null) return show("update");
  show("loading");
  const key = await importKey(fragment.key);
  const answer = await status(relay, fragment.sid);
  if (current !== opened) return;
  if (answer.state !== "open") {
    return show(answer.state === "submitted" || answer.state === "delivered" ? "used" : answer.state);
  }
  const wait = answer.expiresIn * 1000;
  session = {
    relay, sid: fragment.sid, key, deadline: Date.now() + wait, timer: setTimeout(expireIfDue, wait),
    envelope: null, sending: false, failed: false, abort: new AbortController(),
  };
  show("form");
}

async function onSubmit() {
  const current = session;
  if (!current || current.sending) return;
  const values = { server: inputs.server.value, user: inputs.user.value, password: inputs.password.value };
  const problems = checkFields(values);
  showProblems(problems);
  byId("form-problem").textContent = "";
  for (const name of /** @type {const} */ (["server", "user", "password"])) {
    if (problems[name]) return inputs[name].focus();
  }
  showPassword(false);
  setSending(true);
  // Unchanged fields after a failed attempt: post the same bytes again, the first attempt may have arrived.
  const envelope = current.envelope ??= await seal(current.key, current.sid, values);
  if (session !== current) return;
  const result = await submit(current.relay, current.sid, envelope, undefined, current.abort.signal);
  if (session !== current) return;
  const again = result === "busy" || (result === "offline" && !(current.failed && navigator.onLine));
  if (!again) return finish(result === "offline" ? "unavailable" : result);
  current.failed = result === "offline";
  setSending(false);
  byId("form-problem").textContent = result === "busy" ? `${text.busyTitle} ${text.busyText}` : text.offline;
  expireIfDue();
}

/** @param {string} hash */
function open(hash) {
  start(hash).catch(() => finish("unavailable"));
}

document.documentElement.lang = locale;
document.title = `${text.title} – Wristcards`;
for (const element of document.querySelectorAll("[data-text]")) {
  element.textContent = text[/** @type {keyof typeof text} */ (/** @type {HTMLElement} */ (element).dataset.text)];
}

form.addEventListener("submit", (event) => {
  event.preventDefault();
  onSubmit().catch(() => finish("unavailable"));
});
form.addEventListener("input", () => {
  if (session) session.envelope = null;
  updateWarning();
});
eye.addEventListener("click", () => showPassword(eye.getAttribute("aria-pressed") !== "true"));
// A timer can be late on a phone that slept.
document.addEventListener("visibilitychange", expireIfDue);
addEventListener("pagehide", () => {
  opened++;
  clear();
});
addEventListener("pageshow", (event) => {
  if (event.persisted) finish("no-code");
});
// A new code scanned into this tab changes only the fragment and does not load the page again.
addEventListener("hashchange", () => {
  if (location.hash) open(takeFragment());
});
