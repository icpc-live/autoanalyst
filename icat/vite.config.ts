import { defineConfig } from "vitest/config";
export default defineConfig({
  base: "/icat/",
  build: {
    outDir: "build/dist",
    rollupOptions: {
      output: {
        onlyExplicitManualChunks: true,
        manualChunks(id) {
          if (id.includes("/node_modules/zrender/")) return "zrender";
          if (id.includes("/node_modules/flexlayout-react/"))
            return "workspace";
        },
      },
      onwarn(warning, warn) {
        if (
          warning.code !== "MODULE_LEVEL_DIRECTIVE" ||
          !warning.message.includes("use client")
        )
          warn(warning);
      },
    },
  },
  appType: "mpa",
  plugins: [
    {
      name: "contest-navigation",
      configureServer(server) {
        server.middlewares.use((req, _res, next) => {
          if (
            req.url?.startsWith("/icat/contests/") &&
            req.headers.accept?.includes("text/html") &&
            !req.url.split("?")[0]?.match(/\.(js|css|map|png|svg)$/)
          )
            req.url = "/icat/index.html";
          next();
        });
      },
    },
  ],
  server: {
    proxy: { "/api": process.env.ICAT_API ?? "http://127.0.0.1:8100" },
  },
  test: { include: ["src/**/*.test.ts*"] },
});
