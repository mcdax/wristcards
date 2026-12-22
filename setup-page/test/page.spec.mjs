// The page as deployed (the files of public/ with the headers of _headers) in real browsers, with the real relay
// Worker and a test watch behind it. The page's requests to its relay address are answered by the local relay.
import { expect, test as base } from "@playwright/test";
import { RELAYS } from "../public/config.js";
import { STRINGS } from "../public/strings.js";
import { openWatch, randomIp } from "./watch.mjs";

const RELAY = RELAYS.b;
const EN = STRINGS.en;
const ACCOUNT = { server: "https://marker-server.example/", user: "marker-user", password: "marker-password ✓ " };

const test = base.extend({
  servers: [async ({}, use) => use({ origin: process.env.TEST_PAGE, relay: process.env.TEST_RELAY }), { scope: "worker" }],

  /** What stands between page and relay. `answer` may replace a request's answer; everything else reaches the relay. */
  net: [async ({ context, servers }, use) => {
    // The relay counts requests per client address: every test gets its own.
    const ip = randomIp();
    const net = { requests: [], problems: [], answer: async (_route) => false };
    context.on("request", (request) => net.requests.push(request));
    context.on("console", (message) => net.problems.push(message.text()));
    context.on("weberror", (error) => net.problems.push(String(error.error())));
    await context.route(`${RELAY}/**`, async (route) => {
      if (await net.answer(route)) return;
      const request = route.request();
      const response = await fetch(request.url().replace(RELAY, servers.relay), {
        method: request.method(),
        headers: { ...request.headers(), origin: servers.origin, "cf-connecting-ip": ip },
        body: request.postDataBuffer() ?? undefined,
      });
      await route.fulfill({ status: response.status, headers: Object.fromEntries(response.headers), body: Buffer.from(await response.arrayBuffer()) });
    });
    await use(net);
  }, { auto: true }],

  watch: async ({ servers }, use) => {
    const watch = await openWatch(servers.relay, { page: servers.origin });
    await use(watch);
    watch.close();
  },
});

const heading = (page) => page.getByRole("heading", { level: 1 });
const send = (page) => page.getByRole("button", { name: EN.send });

async function fill(page, account = ACCOUNT) {
  await page.getByLabel(EN.server).fill(account.server);
  await page.getByLabel(EN.user, { exact: true }).fill(account.user);
  await page.getByLabel(EN.password, { exact: true }).fill(account.password);
}

const values = (page) => page.locator("input").evaluateAll((inputs) => inputs.map((input) => input.value));
const readOnly = (page) => page.locator("input").evaluateAll((inputs) => inputs.map((input) => input.readOnly));

test("sends the account to the watch, and only there", async ({ page, watch, net, servers }) => {
  const response = await page.goto(watch.url);
  await expect(heading(page)).toHaveText(EN.title);
  expect(page.url()).toBe(`${servers.origin}/`);
  const headers = await response.allHeaders();
  expect(headers["content-security-policy"]).toContain(`connect-src ${Object.values(RELAYS).filter(Boolean).join(" ")};`);
  expect(headers["cache-control"]).toBe("no-store");
  expect(headers["referrer-policy"]).toBe("no-referrer");
  expect(headers["x-frame-options"]).toBe("DENY");

  await fill(page);
  await send(page).click();
  await expect(heading(page)).toHaveText(EN.sentTitle);
  await expect(heading(page)).toBeFocused();
  await expect(page.locator("#message-text")).toHaveText(EN.sentText);
  expect(await watch.message).toEqual({ result: "ok", ...ACCOUNT, size: 4096 });
  expect(await values(page)).toEqual(["", "", ""]);

  const posts = net.requests.filter((request) => request.method() === "POST");
  expect(posts).toHaveLength(1);
  for (const request of net.requests) {
    expect([servers.origin, RELAY]).toContain(new URL(request.url()).origin);
    // Only the page load itself knows the fragment, and a browser never sends it.
    const url = request.isNavigationRequest() ? request.url().split("#")[0] : request.url();
    const sent = [url, JSON.stringify(await request.allHeaders()), (request.postDataBuffer() ?? Buffer.alloc(0)).toString("latin1")].join("\n");
    for (const secret of ["marker-server", "marker-user", "marker-password", watch.keyText]) expect(sent).not.toContain(secret);
  }
  expect(await page.evaluate(() => [localStorage.length, sessionStorage.length, document.cookie])).toEqual([0, 0, ""]);
  expect(net.problems).toEqual([]);
});

test("the form appears only after the relay has confirmed the code", async ({ page, watch, net }) => {
  let release;
  const held = new Promise((resolve) => (release = resolve));
  net.answer = async () => { await held; return false; };
  await page.goto(watch.url);
  await expect(page.getByText(EN.loading)).toBeVisible();
  await expect(page.locator("form")).toBeHidden();
  release();
  await expect(page.locator("form")).toBeVisible();
  await expect(page.getByText(EN.loading)).toBeHidden();
});

test("says so when the watch has to be opened first", async ({ page, watch }) => {
  await page.goto(watch.url);
  await fill(page);
  watch.close();
  await page.waitForTimeout(500);
  await send(page).click();
  await expect(heading(page)).toHaveText(EN.sentTitle);
  await expect(page.locator("#message-text")).toHaveText(EN.sentAwayText);
});

test("a used code asks for no password", async ({ page, context, watch }) => {
  const second = await context.newPage();
  await page.goto(watch.url);
  await second.goto(watch.url);
  await fill(page);
  await fill(second, { ...ACCOUNT, password: "other" });
  await send(page).click();
  await expect(heading(page)).toHaveText(EN.sentTitle);
  await send(second).click();
  await expect(heading(second)).toHaveText(EN.usedTitle);
  expect(await values(second)).toEqual(["", "", ""]);
  const third = await context.newPage();
  await third.goto(watch.url);
  await expect(heading(third)).toHaveText(EN.usedTitle);
  await expect(third.locator("form")).toBeHidden();
});

test("a code cancelled on the watch, before and after the form is shown", async ({ page, context, watch }) => {
  await page.goto(watch.url);
  await fill(page);
  watch.cancel();
  await page.waitForTimeout(500);
  await send(page).click();
  await expect(heading(page)).toHaveText(EN.cancelledTitle);
  const second = await context.newPage();
  await second.goto(watch.url);
  await expect(heading(second)).toHaveText(EN.cancelledTitle);
});

test("a code that runs out clears the form", async ({ page, watch, net, servers }) => {
  // Browsers may fire a timer slightly before Date.now() says so: here the long ones always do.
  await page.addInitScript(() => {
    const real = window.setTimeout;
    window.setTimeout = (run, ms) => real(run, ms > 1000 ? ms - 50 : ms);
  });
  net.answer = async (route) => {
    await route.fulfill({ status: 200, headers: { "access-control-allow-origin": servers.origin }, json: { state: "open", expiresIn: 3 } });
    return true;
  };
  await page.goto(watch.url);
  await fill(page);
  await expect(heading(page)).toHaveText(EN.goneTitle);
  expect(await values(page)).toEqual(["", "", ""]);
});

test("addresses without a usable code", async ({ page, servers, watch }) => {
  const open = async (fragment, title) => {
    await page.goto("about:blank");
    await page.goto(`${servers.origin}/${fragment}`);
    await expect(heading(page)).toHaveText(title);
    await expect(page.locator("form")).toBeHidden();
    expect(page.url()).toBe(`${servers.origin}/`);
  };
  await open("", EN.noCodeTitle);
  await open("#r=b&id=short&key=short", EN.noCodeTitle);
  const { hash } = new URL(watch.url);
  await open(`${hash}&v=2`, EN.updateTitle);
  await open(hash.replace("r=b", "r=zz"), EN.updateTitle);
  await open(hash.replace(watch.sid, "AAAAAAAAAAAAAAAAAAAAAA"), EN.goneTitle);
});

test("a new code scanned into the same tab starts over", async ({ page, servers, watch }) => {
  await page.goto(watch.url);
  await fill(page);
  const next = await openWatch(servers.relay, { page: servers.origin });
  await page.evaluate((hash) => { location.hash = hash; }, new URL(next.url).hash);
  await expect.poll(() => page.url()).toBe(`${servers.origin}/`);
  await expect(page.locator("form")).toBeVisible();
  await expect.poll(() => values(page)).toEqual(["", "", ""]);
  await fill(page);
  await send(page).click();
  expect(await next.message).toMatchObject({ result: "ok", user: ACCOUNT.user });
  next.close();
});

test("no connection: the form stays, the next try sends the same bytes", async ({ page, watch, net }) => {
  await page.goto(watch.url);
  await fill(page);
  net.answer = async (route) => { await route.abort("internetdisconnected"); return true; };
  await send(page).click();
  await expect(page.locator("#form-problem")).toHaveText(EN.offline);
  await expect(send(page)).toBeEnabled();
  expect(await readOnly(page)).toEqual([false, false, false]);
  expect(await values(page)).toEqual([ACCOUNT.server, ACCOUNT.user, ACCOUNT.password]);
  net.answer = async () => false;
  await send(page).click();
  await expect(heading(page)).toHaveText(EN.sentTitle);
  const bodies = net.requests.filter((request) => request.method() === "POST").map((request) => request.postDataBuffer().toString("hex"));
  expect(bodies).toHaveLength(3);
  expect(new Set(bodies).size).toBe(1);
  expect(bodies[0]).toHaveLength(2 * 4096);
});

test("relay down, failing or refusing", async ({ page, context, watch, net, servers }) => {
  const cors = { "access-control-allow-origin": servers.origin };
  await page.goto(watch.url);
  await fill(page);
  net.answer = async (route) => { await route.fulfill({ status: 429, headers: cors }); return true; };
  await send(page).click();
  await expect(page.locator("#form-problem")).toHaveText(`${EN.busyTitle} ${EN.busyText}`);
  // An error page of the platform has no CORS headers: for the page that is a network error. (Playwright adds the
  // headers to made-up answers, so the request fails here instead.)
  net.answer = async (route) => { await route.abort("failed"); return true; };
  await send(page).click();
  await expect(page.locator("#form-problem")).toHaveText(EN.offline);
  await send(page).click();
  await expect(heading(page)).toHaveText(EN.unavailableTitle);
  expect(await values(page)).toEqual(["", "", ""]);
  const second = await context.newPage();
  await second.goto(watch.url);
  await expect(heading(second)).toHaveText(EN.unavailableTitle);
  await expect(second.locator("form")).toBeHidden();
});

test("checks the fields next to them", async ({ page, watch, net }) => {
  await page.goto(watch.url);
  await send(page).click();
  await expect(page.locator("#user-problem")).toHaveText(EN.empty);
  await expect(page.locator("#password-problem")).toHaveText(EN.empty);
  await expect(page.locator("#username")).toBeFocused();
  await fill(page, { ...ACCOUNT, password: "x".repeat(1025) });
  await page.keyboard.press("Enter");
  await expect(page.locator("#user-problem")).toBeEmpty();
  await expect(page.locator("#password-problem")).toHaveText(EN.tooLong);
  expect(net.requests.filter((request) => request.method() === "POST")).toHaveLength(0);

  await page.getByLabel(EN.server).fill("http://10.0.0.2:8080/");
  await expect(page.locator("#server-warning")).toHaveText(EN.notEncrypted);
  await page.getByLabel(EN.server).fill("https://10.0.0.2/");
  await expect(page.locator("#server-warning")).toBeEmpty();
});

test("password can be shown and hidden", async ({ page, watch }) => {
  await page.goto(watch.url);
  await fill(page);
  const password = page.locator("#password");
  await page.getByRole("button", { name: EN.showPassword }).click();
  await expect(password).toHaveAttribute("type", "text");
  await page.getByRole("button", { name: EN.hidePassword }).click();
  await expect(password).toHaveAttribute("type", "password");
});

test("leaving the page forgets the account and the code", async ({ page, watch }) => {
  await page.goto(watch.url);
  await fill(page);
  // Browsers under automation do not keep pages for "back", so the events are sent by hand.
  await page.evaluate(() => dispatchEvent(new PageTransitionEvent("pagehide", { persisted: true })));
  expect(await values(page)).toEqual(["", "", ""]);
  await page.evaluate(() => dispatchEvent(new PageTransitionEvent("pageshow", { persisted: true })));
  await expect(heading(page)).toHaveText(EN.noCodeTitle);
});

test("leaving the page while it sends stops the request and its retry", async ({ page, watch, net }) => {
  await page.goto(watch.url);
  await fill(page);
  let release;
  const held = new Promise((resolve) => (release = resolve));
  net.answer = async (route) => { await held; await route.abort("failed").catch(() => {}); return true; };
  await send(page).click();
  const posts = () => net.requests.filter((request) => request.method() === "POST");
  await expect.poll(() => posts().length).toBe(1);
  expect(await readOnly(page)).toEqual([true, true, true]);
  await page.evaluate(() => dispatchEvent(new PageTransitionEvent("pagehide", { persisted: true })));
  expect(await values(page)).toEqual(["", "", ""]);
  expect(await readOnly(page)).toEqual([false, false, false]);
  // The page itself has given up the request, before the network does.
  await expect.poll(() => posts()[0].failure()).not.toBeNull();
  release();
  await page.waitForTimeout(500);
  expect(posts()).toHaveLength(1);
});

test("fits small screens in every language", async ({ page, watch }) => {
  await page.setViewportSize({ width: 320, height: 568 });
  await page.goto(watch.url);
  await expect(page.locator("form")).toBeVisible();
  for (const [locale, text] of Object.entries(STRINGS)) {
    const wide = await page.evaluate((text) => {
      for (const element of document.querySelectorAll("[data-text]")) element.textContent = text[element.dataset.text];
      return document.documentElement.scrollWidth;
    }, text);
    expect(wide, locale).toBeLessThanOrEqual(320);
  }
  for (const target of await page.locator("input, button, a").all()) {
    const box = await target.boundingBox();
    expect(Math.min(box.width, box.height)).toBeGreaterThanOrEqual(44);
  }
});

test.describe("another language", () => {
  test.use({ locale: "de-DE" });
  test("follows the browser", async ({ page, watch }) => {
    await page.goto(watch.url);
    await expect(heading(page)).toHaveText(STRINGS.de.title);
    await expect(page.locator("html")).toHaveAttribute("lang", "de");
    await expect(page.locator("#send")).toHaveText(STRINGS.de.send);
  });
});
