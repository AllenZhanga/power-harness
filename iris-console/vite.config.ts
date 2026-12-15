import { defineConfig } from "vite";
import vue from "@vitejs/plugin-vue";
export default defineConfig({
  plugins: [vue()],
  base: "/console/",
  server: {
    proxy: {
      "/admin": "http://127.0.0.1:8080",
      "/api": "http://127.0.0.1:8080",
      "/openapi.json": "http://127.0.0.1:8080",
    },
  },
  build: { chunkSizeWarningLimit: 1800 },
});
