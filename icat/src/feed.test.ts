import { it, expect, vi, afterEach } from "vitest";
import { QueryClient } from "@tanstack/react-query";
import { createFeed } from "./feed";
import { standings } from "./live";
import board from "../../api/src/test/resources/contracts/v1/scoreboard.json";
import event from "../../api/src/test/resources/contracts/v1/analysis-scoreboard.json";
import sync from "../../api/src/test/resources/contracts/v1/analysis-sync.json";
import run from "../../api/src/test/resources/contracts/v1/worker-run.json";

afterEach(() => vi.unstubAllGlobals());
const activation = { type: "generation-activated", sequence: 1, generation: 1 };
const submission = { type: "submission", sequence: 2, data: run.data };
const note = {
  type: "commentary",
  sequence: 3,
  data: { id: 42, content: { analystMessage: "South" } },
};
const replay = [
  activation,
  submission,
  note,
  { type: "workers", sequence: 4 },
  { type: "workers", sequence: 5 },
  event,
  { type: "workers", sequence: 7 },
  { type: "workers", sequence: 8 },
  sync,
];
function lines(...frames: unknown[]) {
  return frames.map((f) => JSON.stringify(f) + "\n").join("");
}
it("retries from the applied cursor across fragments, gaps and lost connections", async () => {
  const feed = createFeed("demo");
  const signal = new AbortController().signal;
  const fetch = vi
    .fn()
    .mockResolvedValueOnce(
      new Response(lines(activation, submission) + '{"partial"'),
    )
    .mockResolvedValueOnce(new Response(lines(event)))
    .mockResolvedValueOnce(new Response(lines(...replay)))
    .mockResolvedValueOnce(
      new Response(
        lines(
          sync,
          { type: "submission-removed", sequence: 9, submissionId: "102" },
          { ...note, sequence: 10, data: { ...note.data, id: 43 } },
        ),
      ),
    );
  vi.stubGlobal("fetch", fetch);
  await feed.connect(signal);
  expect(feed.store.getState().warning).toContain("Reconnecting");
  await feed.connect(signal);
  expect(feed.store.getState().warning).toContain("Gap");
  await feed.connect(signal);
  expect(feed.store.getState().view.runs.size).toBe(1);
  expect(feed.store.getState().notice).toBeUndefined();
  await feed.connect(signal);
  expect(feed.store.getState().notice).toBe("South");
  expect(feed.store.getState().view.runs.size).toBe(0);
  await createFeed("demo").connect(signal);
  expect(fetch.mock.calls.map((c) => c[0].split("=")[1])).toEqual([
    "0",
    "2",
    "2",
    "8",
    "0",
  ]);
});
it("keeps activation private through disconnect and isolates late scoreboard responses", async () => {
  const feed = createFeed("demo"),
    signal = new AbortController().signal;
  const fetch = vi
    .fn()
    .mockResolvedValueOnce(
      new Response(
        lines(...replay, { ...activation, generation: 2, sequence: 9 }),
      ),
    );
  let resolve!: (response: Response) => void;
  const delayed = {
    promise: new Promise<Response>((r) => {
      resolve = r;
    }),
  };
  fetch
    .mockReturnValueOnce(delayed.promise)
    .mockResolvedValueOnce(
      new Response(
        lines(
          { ...event, generation: 2, sequence: 10 },
          { ...sync, throughSequence: 10 },
        ),
      ),
    )
    .mockResolvedValueOnce(Response.json({ ...board, generationId: 2 }));
  vi.stubGlobal("fetch", fetch);
  await feed.connect(signal);
  const client = new QueryClient();
  const old = client.fetchQuery(standings("demo", feed.store.getState().view));
  await feed.connect(signal);
  const { view } = feed.store.getState();
  expect(view.messages.size + view.runs.size).toBe(0);
  const options = standings("demo", view);
  await client.fetchQuery(options);
  resolve(Response.json(board));
  await old;
  expect(client.getQueryData(options.queryKey)).toMatchObject({
    generationId: 2,
  });
  client.clear();
});
