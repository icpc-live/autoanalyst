import { defineConfig } from "@playwright/test";
export default defineConfig({
  testDir: "e2e",
  timeout: 75000,
  outputDir: "build/playwright",
  reporter: "list",
  use: {
    actionTimeout: 6000,
    baseURL: process.env.ICAT_API,
    trace: "retain-on-failure",
    screenshot: "only-on-failure",
    viewport: { width: 1420, height: 860 },
  },
});
