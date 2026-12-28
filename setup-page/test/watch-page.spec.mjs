// The page as the watch serves it "on the same Wi-Fi", from an address that browsers do not trust: no crypto.subtle.
import { existsSync, readFileSync } from "node:fs";
import { expect, test } from "@playwright/test";
import { decodeB64url } from "../public/protocol.js";
import { STRINGS } from "../public/strings.js";
import { open } from "../../relay/tools/make-vectors.mjs";

const EN = STRINGS.en;
// Reserved for documentation; every request is answered here.
const WATCH = "http://192.0.2.1:40123";
const SID = "AAAAAAAAAAAAAAAAAAAAAA";
const KEY = "AQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQE";
const TYPES = { html: "text/html", css: "text/css", js: "text/javascript", png: "image/png" };
const csp = readFileSync(new URL("../public/_headers", import.meta.url), "utf8").match(/Content-Security-Policy: (.*)/)[1].replace(/connect-src [^;]*/, "connect-src 'self'");

function file(name) {
  for (const folder of ["watch", "public"]) {
    const url = new URL(`../${folder}/${name}`, import.meta.url);
    if (existsSync(url)) return readFileSync(url);
  }
  return null;
}

test("over plain HTTP the account is encrypted all the same", async ({ page, context }) => {
  const posts = [];
  const problems = [];
  context.on("console", (message) => {
    // Firefox says this about every password field on an http page. That is what this page is, and why it encrypts.
    if (!message.text().includes("Password fields present on an insecure (http://) page")) problems.push(message.text());
  });
  context.on("weberror", (error) => problems.push(String(error.error())));
  await context.route("**/*", async (route) => {
    const request = route.request();
    const { origin, pathname } = new URL(request.url());
    if (origin !== WATCH) return route.abort();
    if (pathname === `/v1/sessions/${SID}`) return route.fulfill({ json: { state: "open", expiresIn: 600 } });
    if (pathname === `/v1/sessions/${SID}/message`) {
      posts.push(request);
      return route.fulfill({ status: 202, json: { pushed: false } });
    }
    const name = pathname.slice(1) || "index.html";
    const body = file(name);
    if (body === null) return route.fulfill({ status: 404 });
    return route.fulfill({ body, contentType: TYPES[name.split(".").pop()], headers: { "content-security-policy": csp } });
  });

  await page.goto(`${WATCH}/#r=w&id=${SID}&key=${KEY}`);
  await expect(page.locator("form")).toBeVisible();
  expect(await page.evaluate(() => isSecureContext)).toBe(false);
  await page.getByLabel(EN.server).fill("https://marker-server.example/");
  await page.getByLabel(EN.user, { exact: true }).fill("marker-user");
  await page.getByLabel(EN.password, { exact: true }).fill("marker-password ✓ ");
  await page.getByRole("button", { name: EN.send }).click();
  await expect(page.getByRole("heading", { level: 1 })).toHaveText(EN.sentTitle);
  await expect(page.locator("#message-text")).toHaveText(EN.sentAwayText);

  expect(posts).toHaveLength(1);
  const envelope = new Uint8Array(posts[0].postDataBuffer());
  expect(Buffer.from(envelope).toString("latin1")).not.toContain("marker");
  expect(await open(decodeB64url(KEY, 32), SID, envelope))
    .toEqual({ result: "ok", server: "https://marker-server.example/", user: "marker-user", password: "marker-password ✓ " });
  expect(problems).toEqual([]);
});
