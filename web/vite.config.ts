import tailwindcss from "@tailwindcss/vite";
import react from "@vitejs/plugin-react";
import { defineConfig } from "vitest/config";

export default defineConfig({
  plugins: [react(), tailwindcss()],
  server: {
    // Must match the redirect URI registered for the "docflow-web" client in Keycloak, and the
    // origin presigned storage URLs are signed for. Stop the web container first
    // (docker compose stop web): it holds the same port.
    port: 5980,
    strictPort: true,
    // Same origin in development too. In the Docker image, nginx does this (nginx.conf).
    proxy: {
      "/api": "http://localhost:8980",
      "/oauth2": "http://localhost:8980",
      "/login/oauth2": "http://localhost:8980",
      "/logout": "http://localhost:8980",
      // Presigned upload/download URLs: forwarded to SeaweedFS with the Host header unchanged
      // (changeOrigin false), because the signature covers "localhost:5980".
      "/docflow-blobs": { target: "http://localhost:59000", changeOrigin: false },
    },
  },
  test: {
    environment: "jsdom",
    setupFiles: ["./src/test/setup.ts"],
  },
});
