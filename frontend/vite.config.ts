import { defineConfig } from "vitest/config";
import { loadEnv } from "vite";
import react from "@vitejs/plugin-react";
export default defineConfig(({ mode }) => {
  const env = loadEnv(mode, process.cwd(), "GATEWAY_");
  return {
    plugins: [react()],
    server: {
      port: 5173,
      proxy: {
        "/api/v1/": {
          target: env.GATEWAY_PROXY || "http://localhost:8080",
          changeOrigin: true,
        },
      },
    },
    test: {
      environment: "jsdom",
      include: ["tests/*.test.tsx"],
      setupFiles: ["tests/setup.ts"],
      coverage: {
        provider: "v8",
        include: ["src/**/*.{ts,tsx}"],
        thresholds: { lines: 90, branches: 90 },
      },
    },
  };
});
