import { vi, expect, it, afterEach } from "vitest";
import note from "../../api/src/test/resources/contracts/v1/note-write.json";
import { send } from "./Commentary";
afterEach(() => vi.unstubAllGlobals());
it("resends the identical note after an ambiguous failure and stops on conflict", async () => {
  const fetch = vi
    .fn()
    .mockRejectedValueOnce(new Error("Lost"))
    .mockResolvedValueOnce(Response.json({ id: 2 }))
    .mockResolvedValueOnce(
      Response.json({ message: "Conflict" }, { status: 409 }),
    );
  vi.stubGlobal("fetch", fetch);
  await send("demo", undefined, note);
  expect(fetch.mock.calls[0]![1].body).toEqual(fetch.mock.calls[1]![1].body);
  await expect(
    send("demo", 2, { ...note, expectedRevision: 1 }),
  ).rejects.toMatchObject({ status: 409 });
  expect(fetch).toHaveBeenCalledTimes(3);
});
