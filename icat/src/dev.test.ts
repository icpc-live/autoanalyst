import { createServer } from "vite";
import { createServer as api } from "node:http";
import { expect, it } from "vitest";

it("serves direct navigation and proxies /api without swallowing errors", async () => {
  const backend = api((req, res) => {
    res
      .writeHead(req.url === "/api/v1/contests/demo/status" ? 200 : 404)
      .end("proxy");
  });
  await new Promise<void>((resolve) => backend.listen(0, "127.0.0.1", resolve));
  const addr = backend.address();
  if (!addr || typeof addr === "string") throw Error();
  const server = await createServer({
    optimizeDeps: { noDiscovery: true },
    server: {
      host: "127.0.0.1",
      port: 0,
      proxy: { "/api": "http://127.0.0.1:" + addr.port },
    },
  });
  try {
    await server.listen();
    const url = server.resolvedUrls!.local[0]!;
    const get = (path: string) =>
      fetch(new URL(path, url), { headers: { Accept: "text/html" } });
    expect(await (await get("contests/demo/status")).text()).toContain(
      "main.tsx",
    );
    expect(await (await get("/api/v1/contests/demo/status")).text()).toBe(
      "proxy",
    );
    expect((await get("/api/unknown")).status).toBe(404);
    expect((await get("assets/missing.js")).status).toBe(404);
  } finally {
    backend.close();
    await server.close();
  }
});
