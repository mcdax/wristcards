// Tests run inside workerd (the Workers runtime) with the bindings from wrangler.jsonc; no Cloudflare account,
// no network.
import { cloudflareTest } from "@cloudflare/vitest-plugin";
import { defineConfig } from "vitest/config";

export default defineConfig({
  plugins: [cloudflareTest({ wrangler: { configPath: "./wrangler.jsonc" } })],
  test: {
    include: ["test/**/*.test.js"],
  },
});
