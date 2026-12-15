import { defineConfig } from "@playwright/test";
export default defineConfig({
  testDir: "./tests",
  globalSetup: "./tests/setup.ts",
  workers: 1,
  timeout: 60000,
  expect: { timeout: 10000 },
  use: {
    baseURL: process.env.IRIS_TEST_URL || "http://127.0.0.1:8080",
    storageState: "../.run/browser-auth.json",
    viewport: { width: 1440, height: 1000 },
    trace: "retain-on-failure",
    screenshot: "only-on-failure",
  },
  reporter: [
    ["list"],
    ["html", { open: "never", outputFolder: "../.run/playwright-report" }],
  ],
  outputDir: "../.run/browser-results",
});
