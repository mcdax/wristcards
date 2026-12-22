import { defineConfig, devices } from "@playwright/test";

export default defineConfig({
  testDir: "test",
  testMatch: "*.spec.mjs",
  globalSetup: "./test/servers.mjs",
  fullyParallel: true,
  workers: 3,
  forbidOnly: true,
  retries: 0,
  timeout: 45_000,
  reporter: "list",
  use: { locale: "en-US" },
  projects: [
    { name: "chromium", use: { ...devices["Pixel 7"] } },
    { name: "webkit", use: { ...devices["iPhone 15"] } },
    // Firefox has no mobile emulation in Playwright; a phone-sized window is the nearest.
    { name: "firefox", use: { browserName: "firefox", viewport: { width: 393, height: 727 } } },
  ],
});
