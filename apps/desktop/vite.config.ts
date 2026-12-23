import { fileURLToPath } from "node:url";
import { defineConfig } from "vite";
import react from "@vitejs/plugin-react";

const host = process.env.TAURI_DEV_HOST;

export default defineConfig({
  resolve: {
    alias: Object.fromEntries(["react", "react-dom", "lucide-react", "@tauri-apps"].map(pkg =>
      [pkg, fileURLToPath(new URL(`./node_modules/${pkg}`, import.meta.url))]
    )),
  },
  plugins: [react()],
  clearScreen: false,
  server: {
    fs: { allow: [".", "../../packages"] },
    port: 1420,
    strictPort: true,
    host: host || false,
    hmr: host
      ? {
          protocol: "ws",
          host,
          port: 1421,
        }
      : undefined,
    watch: {
      ignored: ["**/src-tauri/**"],
    },
  },
});
