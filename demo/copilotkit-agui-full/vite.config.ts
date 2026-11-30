import { defineConfig } from "vite";
import react from "@vitejs/plugin-react";

const target = process.env.VITE_AGENT_PROXY_TARGET || "http://127.0.0.1:8100";

export default defineConfig({
  plugins: [react()],
  server: {
    proxy: {
      "/agui": { target, changeOrigin: true },
      "/threads": { target, changeOrigin: true },
      "/files": { target, changeOrigin: true },
      "/models": { target, changeOrigin: true },
      "/skills": { target, changeOrigin: true },
      "/tools": { target, changeOrigin: true },
      "/mcp": { target, changeOrigin: true },
    },
  },
});
