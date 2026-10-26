import { defineConfig } from "@playwright/test";

export default defineConfig({
  testDir: "./tests",
  fullyParallel: true,
  workers: 2,
  reporter: "list",
  use: {
    baseURL: "http://127.0.0.1:4173",
    browserName: "chromium",
    headless: true,
    screenshot: "only-on-failure",
  },
  webServer: {
    command: "node tools/preview-server.js",
    url: "http://127.0.0.1:4173/plugins/tserver-admin/ui/index.html",
    reuseExistingServer: !process.env.CI,
  },
});
