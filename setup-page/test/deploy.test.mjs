// deploy.sh and ci/setup_page_verify.sh in a throwaway repository. The upload is replaced by a copy into a
// directory, which a small server then serves like the live page. The container is checked by container.sh.
import assert from "node:assert/strict";
import { execFile, execFileSync } from "node:child_process";
import { chmodSync, cpSync, existsSync, mkdirSync, mkdtempSync, readFileSync, rmSync, writeFileSync } from "node:fs";
import { createServer } from "node:http";
import { tmpdir } from "node:os";
import { join } from "node:path";
import { after, before, beforeEach, test } from "node:test";
import { fileURLToPath } from "node:url";

const ROOT = fileURLToPath(new URL("../..", import.meta.url));
const dir = mkdtempSync(join(tmpdir(), "wristcards-deploy-"));
const [repo, bin, live] = ["repo", "bin", "live"].map((name) => join(dir, name));
const git = (...args) => execFileSync("git", ["-C", repo, "-c", "user.name=test", "-c", "user.email=test@example.org", ...args], { encoding: "utf8" }).trim();
const commit = () => (git("add", "-A"), git("commit", "-qm", "test"), git("rev-parse", "HEAD"));
const run = (script, ...args) => new Promise((resolve) => {
  const env = { ...process.env, PATH: `${bin}:${process.env.PATH}`, LIVE: live, VERIFY_WAIT: "0" };
  execFile(join(repo, script), args, { env, encoding: "utf8" }, (error, stdout, stderr) => resolve({ code: error?.code ?? 0, stdout, stderr }));
});

/** Headers as in _headers; a test may change them. */
let headers;
const server = createServer((request, response) => {
  const file = join(live, request.url === "/" ? "index.html" : request.url);
  // The worst case: an unknown path answers with index.html.
  response.writeHead(200, headers).end(readFileSync(existsSync(file) ? file : join(live, "index.html")));
});
let origin;
let head;

before(async () => {
  for (const path of ["setup-page/public", "setup-page/deploy.sh", "setup-page/wrangler.jsonc", "setup-page/package.json", "ci/setup_page_verify.sh"]) {
    cpSync(join(ROOT, path), join(repo, path), { recursive: true });
  }
  mkdirSync(bin);
  writeFileSync(join(bin, "npx"), '#!/bin/sh\necho "$@"\nrm -rf "$LIVE"\ncp -R "$(dirname "$5")/public" "$LIVE"\n');
  chmodSync(join(bin, "npx"), 0o755);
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
beforeEach(async () => {
  git("reset", "-q", "--hard", head);
  headers = Object.fromEntries([...readFileSync(join(repo, "setup-page/public/_headers"), "utf8").matchAll(/^ {2}(\S+): (.*)$/gm)].map((m) => [m[1], m[2]]));
  const result = await run("setup-page/deploy.sh");
  assert.equal(result.code, 0, result.stderr);
  assert.match(result.stdout, new RegExp(`^--no-install wrangler deploy --config \\S+/wrangler.jsonc --message Setup page ${head}\n`));
});

const differs = async (reason, ...args) => {
  const result = await run("ci/setup_page_verify.sh", ...args, origin);
  assert.equal(result.code, 1, result.stdout);
  assert.match(result.stderr, reason);
};

test("the deployed page is the repository's", async () => {
  assert.equal(readFileSync(join(live, "version.txt"), "utf8"), `${head}\n`);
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

test("the upload comes from the commit: with _headers, without files that git ignores", async () => {
  const ignored = join(repo, "setup-page/public/ignored.js");
  writeFileSync(join(repo, ".git/info/exclude"), "ignored.js\n");
  writeFileSync(ignored, "");
  const result = await run("setup-page/deploy.sh");
  rmSync(ignored);
  assert.equal(result.code, 0, result.stderr);
  assert.equal(existsSync(join(live, "ignored.js")), false);
  assert.equal(readFileSync(join(live, "_headers"), "utf8"), readFileSync(join(ROOT, "setup-page/public/_headers"), "utf8"));
});

test("only a clean commit of main is deployed", async () => {
  writeFileSync(join(repo, "setup-page/public/extra.js"), "");
  assert.match((await run("setup-page/deploy.sh")).stderr, /uncommitted/);
  commit();
  assert.match((await run("setup-page/deploy.sh")).stderr, /not on main/);
  assert.equal(existsSync(join(live, "extra.js")), false);
});
