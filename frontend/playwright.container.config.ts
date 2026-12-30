import { defineConfig } from "@playwright/test";
import defaults from "./playwright.config";

// Exercise the same browser journey through the isolated static server.
export default defineConfig({
  ...defaults,
  use: { ...defaults.use, baseURL: "http://127.0.0.1:18080" },
  webServer: undefined,
});
