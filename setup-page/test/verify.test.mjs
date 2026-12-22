// ci/setup_page_verify.sh in a throwaway repository, against a small server that serves a copy of the page. The real
// container is checked by container.sh.
import assert from "node:assert/strict";
import { execFile, execFileSync } from "node:child_process";
import { cpSync, existsSync, mkdtempSync, readFileSync, rmSync, writeFileSync } from "node:fs";
import { createServer } from "node:http";
import { tmpdir } from "node:os";
import { join } from "node:path";
import { after, before, beforeEach, test } from "node:test";
import { fileURLToPath } from "node:url";

const ROOT = fileURLToPath(new URL("../..", import.meta.url));
const dir = mkdtempSync(join(tmpdir(), "wristcards-verify-"));
const [repo, live] = ["repo", "live"].map((name) => join(dir, name));
const git = (...args) => execFileSync("git", ["-C", repo, "-c", "user.name=test", "-c", "user.email=test@example.org", ...args], { encoding: "utf8" }).trim();
const commit = () => (git("add", "-A"), git("commit", "-qm", "test"), git("rev-parse", "HEAD"));
const run = (script, ...args) => new Promise((resolve) => {
  const env = { ...process.env, VERIFY_WAIT: "0" };
  execFile(join(repo, script), args, { env, encoding: "utf8" }, (error, stdout, stderr) => resolve({ code: error?.code ?? 0, stdout, stderr }));
});

/** Headers as in _headers; a test may change them. */
let headers;
const server = createServer((request, response) => {
  const file = join(live, request.url === "/" ? "index.html" : request.url);
  // Like some hosts: an unknown path answers with index.html.
  response.writeHead(200, headers).end(readFileSync(existsSync(file) ? file : join(live, "index.html")));
});
let origin;
let head;

before(async () => {
  for (const path of ["setup-page/public", "setup-page/package.json", "ci/setup_page_verify.sh"]) {
    cpSync(join(ROOT, path), join(repo, path), { recursive: true });
  }
  git("init", "-q");
  head = commit();
  git("update-ref", "refs/remotes/origin/main", head);
  await new Promise((resolve) => server.listen(0, "127.0.0.1", resolve));
  origin = `http://127.0.0.1:${server.address().port}`;
});
after(() => {
  server.close();
  rmSync(dir, { recursive: true });
});
beforeEach(() => {
  git("reset", "-q", "--hard", head);
  headers = Object.fromEntries([...readFileSync(join(repo, "setup-page/public/_headers"), "utf8").matchAll(/^ {2}(\S+): (.*)$/gm)].map((m) => [m[1], m[2]]));
  rmSync(live, { recursive: true, force: true });
  cpSync(join(repo, "setup-page/public"), live, { recursive: true });
  writeFileSync(join(live, "version.txt"), `${head}\n`);
});

const differs = async (reason, ...args) => {
  const result = await run("ci/setup_page_verify.sh", ...args, origin);
  assert.equal(result.code, 1, result.stdout);
  assert.match(result.stderr, reason);
};

test("the deployed page is the repository's", async () => {
  for (const args of [[], ["--commit", head]]) {
    const result = await run("ci/setup_page_verify.sh", ...args, origin);
    assert.equal(result.code, 0, result.stderr);
    for (const path of ["/", "/app.js", "/icon.png", "/strings.js"]) assert.ok(result.stdout.includes(`ok: ${path}\n`), path);
  }
});

test("a changed or missing file is found", async () => {
  writeFileSync(join(live, "app.js"), `${readFileSync(join(live, "app.js"), "utf8")}\n`);
  await differs(/\/app\.js differs/);
  rmSync(join(live, "protocol.js"));
  await differs(/\/protocol\.js differs/);
});

test("a changed, missing or doubled header is found", async () => {
  const policy = "Content-Security-Policy";
  const good = headers[policy];
  for (const value of [good.replace("connect-src", "connect-src https://evil.example"), [good, "default-src *"], undefined]) {
    headers = Object.fromEntries(Object.entries({ ...headers, [policy]: value }).filter(([, v]) => v !== undefined));
    await differs(/Content-Security-Policy is/);
  }
});

test("a page from outside main, of another commit or without one is found", async () => {
  await differs(/not at 0{40}/, "--commit", "0".repeat(40));
  writeFileSync(join(live, "version.txt"), `${"1".repeat(40)}\n`);
  await differs(/not on main/);
  rmSync(join(live, "version.txt"));
  await differs(/names no commit/);
});
