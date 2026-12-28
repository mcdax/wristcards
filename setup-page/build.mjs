// Bundles AES-GCM of @noble/ciphers (MIT, audited) into watch/gcm.js. The result is committed; a test compares it.
import { build } from "esbuild";
import { readFileSync, writeFileSync } from "node:fs";
import { fileURLToPath } from "node:url";

const path = (name) => fileURLToPath(new URL(name, import.meta.url));

/** The text of watch/gcm.js; also writes it if `write` is set. */
export async function bundle({ write = false } = {}) {
  const { version } = JSON.parse(readFileSync(path("node_modules/@noble/ciphers/package.json"), "utf8"));
  const license = readFileSync(path("node_modules/@noble/ciphers/LICENSE"), "utf8").trim();
  const { outputFiles } = await build({
    stdin: { contents: 'export { gcm } from "@noble/ciphers/aes.js"', resolveDir: path(".") },
    bundle: true, format: "esm", target: "es2022", legalComments: "none", write: false,
    banner: { js: `// Made by setup-page/build.mjs from @noble/ciphers ${version}. Do not edit.\n/*!\n${license}\n*/` },
  });
  if (write) writeFileSync(path("watch/gcm.js"), outputFiles[0].contents);
  return outputFiles[0].text;
}

if (process.argv[1] === fileURLToPath(import.meta.url)) await bundle({ write: true });
