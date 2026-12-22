// Checks on the deployed files themselves: headers, addresses, texts, form attributes, colours.
import assert from "node:assert/strict";
import { existsSync, readdirSync, readFileSync } from "node:fs";
import { test } from "node:test";
import { RELAYS } from "../public/config.js";
import { pickLocale, STRINGS } from "../public/strings.js";
import { FALLBACK_ORIGIN, PAGE_ORIGIN } from "./watch.mjs";

const read = (path) => readFileSync(new URL(path, import.meta.url), "utf8");
const FILES = ["_headers", "app.js", "config.js", "icon.png", "index.html", "protocol.js", "setup.css", "strings.js"];
const html = read("../public/index.html");
const css = read("../public/setup.css");
const scripts = ["app.js", "config.js", "protocol.js", "strings.js"].map((name) => read(`../public/${name}`));
const relays = Object.values(RELAYS).filter((url) => url !== null);
const PRIVACY = "https://mcdax.github.io/wristcards/privacy";

test("nothing but the known files is deployed", () => {
  assert.deepEqual(readdirSync(new URL("../public", import.meta.url)).sort(), FILES);
});

test("relay table: ids and plain https origins, at least one in use", () => {
  assert.ok(relays.length >= 1);
  assert.equal(new Set(relays).size, relays.length);
  for (const [rid, url] of Object.entries(RELAYS)) {
    assert.match(rid, /^[a-z0-9]{1,4}$/);
    if (url !== null) assert.equal(url, new URL(url).origin.replace(/^http:/, "https:"));
  }
});

test("the page's address is the same everywhere", () => {
  const { homepage } = JSON.parse(read("../package.json"));
  assert.equal(homepage, PAGE_ORIGIN);
  assert.equal(read("../wrangler.jsonc").match(/"pattern": "([^"]*)", "custom_domain": true/)[1], new URL(homepage).host);
  // The relays accept the page and its fallback on the maintainer's server; pages of the signed list may follow.
  assert.deepEqual(read("../../relay/wrangler.jsonc").match(/"PAGE_ORIGINS": "([^"]*)"/)[1].split(" ").slice(0, 2), [homepage, FALLBACK_ORIGIN]);
  assert.ok(read("../../.github/workflows/verify-page.yml").includes(`setup_page_verify.sh ${FALLBACK_ORIGIN}\n`));
});

test("relay a is the address the Worker is deployed to", () => {
  const [, host] = read("../../relay/wrangler.jsonc").match(/"pattern": "([^"]*)", "custom_domain": true/);
  assert.equal(RELAYS.a, `https://${host}`);
});

test("the app's page address and relays are the page's", (t) => {
  const app = Object.fromEntries([...read("../../gradle.properties").matchAll(/^wristcards\.(setup\w+)=(.*)$/gm)].map((m) => [m[1], m[2].trim()]));
  if (!("setupPageOrigin" in app)) return t.skip("the app has no setup addresses yet");
  assert.equal(app.setupPageOrigin, PAGE_ORIGIN);
  assert.equal(app.setupPageFallback, FALLBACK_ORIGIN);
  for (const [name, url] of Object.entries(app)) {
    // An empty address: the app leaves the relay out.
    if (name.startsWith("setupRelay") && url !== "") assert.equal(RELAYS[name.slice("setupRelay".length).toLowerCase()], url, name);
  }
});

test("the page knows every relay of the signed list, and the relays every page", (t) => {
  const list = new URL("../../docs/endpoints-v1.txt", import.meta.url);
  if (!existsSync(list)) return t.skip("no list published yet");
  const origins = read("../../relay/wrangler.jsonc").match(/"PAGE_ORIGINS": "([^"]*)"/)[1].split(" ");
  for (const [, origin] of readFileSync(list, "utf8").matchAll(/^page (\S+)$/gm)) assert.ok(origins.includes(origin), origin);
  for (const [, rid, url] of readFileSync(list, "utf8").matchAll(/^relay (\S+) (\S+)$/gm)) assert.equal(RELAYS[rid], url, rid);
});

test("headers are exactly these, and connect-src is exactly the relay table", () => {
  assert.equal(read("../public/_headers"), `/*
  Content-Security-Policy: default-src 'none'; script-src 'self'; style-src 'self'; img-src 'self'; connect-src ${relays.join(" ")}; form-action 'none'; base-uri 'none'; frame-ancestors 'none'
  Referrer-Policy: no-referrer
  X-Content-Type-Options: nosniff
  Cache-Control: no-store
  X-Frame-Options: DENY
  Cross-Origin-Opener-Policy: same-origin
  Strict-Transport-Security: max-age=31536000
  X-Robots-Tag: noindex
`);
});

test("no address outside the page but the relays and the privacy policy", () => {
  const all = [html, css, ...scripts].join("\n");
  const found = new Set(all.match(/\b(?:https?|wss?):\/\/[\w.-]+[^\s"'<>)`]*/g));
  assert.deepEqual([...found].sort(), [...relays, PRIVACY].sort());
  assert.doesNotMatch(all, /["'(]\/\/\w/);
  assert.doesNotMatch(css, /@import|url\(/);
});

test("nothing inline, nothing built from strings, nothing stored or logged", () => {
  assert.doesNotMatch(html, /<script(?![^>]*\bsrc=)|<style|\sstyle=|\son\w+=|nomodule|user-scalable|maximum-scale/i);
  for (const source of scripts) {
    assert.doesNotMatch(source, /innerHTML|outerHTML|insertAdjacentHTML|document\.write|\beval\b|new Function|\.style\b/);
    assert.doesNotMatch(source, /localStorage|sessionStorage|indexedDB|\.cookie|console\./);
    assert.doesNotMatch(source, /"decrypt"|\.decrypt\(/);
  }
});

test("the fragment leaves the address bar before anything else runs", () => {
  const app = scripts[0].replace(/^\s*(\/\/.*)?\n/gm, "");
  const statements = app.split("\n").filter((line) => !line.startsWith("import "));
  assert.equal(statements[0], "Promise.resolve(takeFragment()).then(open);");
  assert.match(app, /function takeFragment\(\) \{\s+const \{ hash \} = location;\s+history\.replaceState\(null, "", location\.pathname\);\s+return hash;/);
});

/** Attributes of the element with this id. */
function attributes(id) {
  const tag = html.match(new RegExp(`<\\w+ [^>]*\\bid="${id}"[^>]*>`))?.[0] ?? assert.fail(`no #${id}`);
  return Object.fromEntries([...tag.matchAll(/([\w-]+)="([^"]*)"/g)].map((m) => [m[1], m[2]]));
}

test("form fields are what password managers and phone keyboards expect", () => {
  const plain = { autocapitalize: "none", autocorrect: "off", spellcheck: "false" };
  for (const [id, want] of Object.entries({
    server: { name: "server", type: "text", inputmode: "url", autocomplete: "url", enterkeyhint: "next", ...plain },
    username: { name: "username", type: "text", inputmode: "email", autocomplete: "username", enterkeyhint: "next", ...plain },
    password: { name: "password", type: "password", autocomplete: "current-password", enterkeyhint: "send" },
  })) {
    const got = attributes(id);
    for (const [name, value] of Object.entries(want)) assert.equal(got[name], value, `${id} ${name}`);
    assert.match(html, new RegExp(`<label for="${id}"`));
    for (const target of got["aria-describedby"].split(" ")) assert.equal(attributes(target)["aria-live"], "polite");
  }
  assert.equal(attributes("eye").type, "button");
  assert.equal(attributes("send").type, "submit");
});

test("the HTML's own texts are the English ones", () => {
  const found = [...html.matchAll(/data-text="(\w+)">([^<]*)</g)];
  assert.ok(found.length >= 9);
  for (const [, name, value] of found) assert.equal(value, STRINGS.en[name], name);
  assert.equal(attributes("eye")["aria-label"], STRINGS.en.showPassword);
});

const RES = "../../app/src/main/res/";
const folder = (locale) => (locale === "en" ? "values" : `values-${locale.replace("-", "-r")}`);

test("languages are those of the app, each with every text", () => {
  const app = readdirSync(new URL(RES, import.meta.url)).filter((d) => {
    try { return /name="field_server"/.test(read(`${RES}${d}/strings.xml`)); } catch { return false; }
  });
  assert.deepEqual(Object.keys(STRINGS).map(folder).sort(), app.sort());
  for (const [locale, text] of Object.entries(STRINGS)) {
    assert.deepEqual(Object.keys(text), Object.keys(STRINGS.en), locale);
    for (const [name, value] of Object.entries(text)) assert.ok(value.trim() === value && value !== "", `${locale} ${name}`);
  }
});

test("field texts are the app's own", () => {
  for (const [locale, text] of Object.entries(STRINGS)) {
    const xml = read(`${RES}${folder(locale)}/strings.xml`);
    for (const [name, resource] of Object.entries({
      server: "field_server", user: "field_user", password: "field_password", showPassword: "show_password", hidePassword: "hide_password",
    })) {
      const value = xml.match(new RegExp(`name="${resource}">(.*?)</string>`))[1].replace(/\\(['"])/g, "$1");
      assert.equal(text[name], value, `${locale} ${name}`);
    }
  }
});

test("the QR code hint quotes the app's button", (t) => {
  if (!read(`${RES}values/strings.xml`).includes('name="setup_on_phone"')) return t.skip("the app has no such button yet");
  for (const [locale, text] of Object.entries(STRINGS)) {
    const button = read(`${RES}${folder(locale)}/strings.xml`).match(/name="setup_on_phone">(.*?)<\/string>/)[1].replace(/\\(['"])/g, "$1");
    assert.ok(text.noCodeStep2.includes(button), `${locale}: ${button}`);
  }
});

test("texts promise the encryption exactly and name nothing in between", () => {
  assert.equal(STRINGS.en.note, "End-to-end encrypted between your phone and your watch.");
  for (const [locale, text] of Object.entries(STRINGS)) {
    for (const [name, value] of Object.entries(text)) {
      assert.doesNotMatch(value, /relay|relais|cloudflare|github|worker|[<>&]/i, `${locale} ${name}`);
    }
  }
});

test("language choice", () => {
  for (const [languages, want] of [
    [["de-AT", "en"], "de"], [["zh-TW"], "zh-TW"], [["zh-HK"], "zh-TW"], [["zh-Hant-MO"], "zh-TW"], [["zh"], "zh-CN"],
    [["zh-Hans-CN"], "zh-CN"], [["pt"], "pt-BR"], [["pt-PT"], "pt-BR"], [["uk-UA"], "uk"], [["fi", "sv-FI"], "sv"],
    [["fi"], "en"], [[], "en"], [["constructor"], "en"],
  ]) assert.equal(pickLocale(languages), want, languages.join());
});

test("text contrast is at least 4.5:1 in both themes", () => {
  const themes = [...css.matchAll(/:root \{([^}]*)\}/g)].map((m) =>
    Object.fromEntries([...m[1].matchAll(/--([\w-]+): #(\w{6});/g)].map((v) => [v[1], v[2]])));
  assert.equal(themes.length, 2);
  const light = (hex) => {
    const [r, g, b] = hex.match(/../g).map((v) => parseInt(v, 16) / 255).map((v) => (v <= 0.04045 ? v / 12.92 : ((v + 0.055) / 1.055) ** 2.4));
    return 0.2126 * r + 0.7152 * g + 0.0722 * b;
  };
  for (const theme of themes) {
    const check = (front, back, least) => {
      const [hi, lo] = [light(theme[front]), light(theme[back])].sort((a, b) => b - a);
      assert.ok((hi + 0.05) / (lo + 0.05) >= least, `${front} on ${back}: ${((hi + 0.05) / (lo + 0.05)).toFixed(2)}`);
    };
    for (const front of ["text", "muted", "problem", "warning", "accent"]) check(front, "background", 4.5);
    for (const front of ["text", "muted"]) check(front, "field", 4.5);
    check("on-accent", "accent", 4.5);
    check("line", "background", 3);
    check("check", "check-background", 3);
  }
});
