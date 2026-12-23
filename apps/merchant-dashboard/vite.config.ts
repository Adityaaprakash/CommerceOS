import tailwindcss from "@tailwindcss/vite";
import react from "@vitejs/plugin-react";
import { defineConfig, loadEnv } from "vite";

export default defineConfig(({ mode }) => {
  const env = loadEnv(mode, process.cwd(), "VITE_");
  const devProxyTarget = env.VITE_DEV_API_PROXY_TARGET?.trim() || "http://127.0.0.1:8080";

  return {
    plugins: [react(), tailwindcss()],
    server: {
      port: 5173,
      strictPort: true,
      proxy: {
        "/api": {
          target: devProxyTarget,
          changeOrigin: false,
          secure: false,
        },
      },
    },
    build: {
      sourcemap: false,
    },
  };
});
