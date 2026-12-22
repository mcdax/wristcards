// Playwright's global setup: one page server (with _headers applied) and one relay for the whole run.
import { startRelay, startWrangler } from "./watch.mjs";

export default async function servers() {
  const page = await startWrangler(["dev", "--config", "wrangler.jsonc"], "/");
  try {
    const relay = await startRelay(page.base);
    process.env.TEST_PAGE = page.base;
    process.env.TEST_RELAY = relay.base;
    return () => Promise.all([page.stop(), relay.stop()]);
  } catch (error) {
    await page.stop();
    throw error;
  }
}
