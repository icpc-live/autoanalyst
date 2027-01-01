import { createStore } from "zustand/vanilla";
import { base, type Model } from "./api";

type Frame = Model["AnalysisFrame"];
export type Run = Model["run.v1"];
export type Message = Model["Commentary"];

function empty() {
  return {
    generation: 0,
    cursor: 0,
    boardRevision: 0,
    workersRevision: 0,
    contest: undefined as Model["v1"] | undefined,
    through: 0,
    runs: new Map<string, Run>(),
    messages: new Map<number, Message>(),
    activityRevision: 0,
  };
}
export type Snapshot = ReturnType<typeof empty>;
type Connection = "Replaying" | "Disconnected" | "Live";
type State = {
  view: Snapshot;
  connection: Connection;
  warning?: string;
  notice?: string;
};

export function createFeed(id: string) {
  const store = createStore<State>(() => ({
    view: empty(),
    connection: "Replaying",
  }));
  // Keep incomplete replays private, even if the transport drops mid-replacement.
  let pending = empty(),
    replay = true,
    replacing = false,
    dirty = false;
  let notice: string | undefined;
  function apply(frame: Frame) {
    if (frame.type === "sync-complete") {
      if (!replay || frame.throughSequence !== pending.cursor || replacing)
        throw Error("Invalid replay boundary");
      replay = false;
      flush();
      return;
    }
    if (!Number.isSafeInteger(frame.sequence) || frame.sequence < 1)
      throw Error("Invalid sequence");
    if (frame.sequence <= pending.cursor) return;
    if (frame.sequence !== pending.cursor + 1)
      throw Error("Gap in analysis feed");
    if (!dirty) {
      pending = { ...pending };
      dirty = true;
    }
    const view = store.getState().view;
    switch (frame.type) {
      case "generation-activated":
        pending = empty();
        replacing = true;
        notice = undefined;
        pending.generation = frame.generation;
        break;
      case "state":
        if (frame.data.generation.id !== pending.generation)
          throw Error("Incorrect contest generation");
        pending.contest = frame.data.contest;
        pending.through = frame.data.generation.throughSequence;
        pending.activityRevision = frame.sequence;
        break;
      case "contest-head":
        if (frame.generation.id !== pending.generation)
          throw Error("Incorrect head generation");
        pending.through = frame.generation.throughSequence;
        break;
      case "submission":
      case "submission-removed":
        if (pending.runs === view.runs) pending.runs = new Map(pending.runs);
        if (frame.type === "submission")
          pending.runs.set(frame.data.id, frame.data);
        else pending.runs.delete(frame.submissionId);
        pending.activityRevision = frame.sequence;
        break;
      case "commentary": {
        if (pending.messages === view.messages)
          pending.messages = new Map(pending.messages);
        const item = frame.data;
        if (
          !replay &&
          !replacing &&
          !item.content.retracted &&
          !pending.messages.has(item.id)
        )
          notice = item.content.analystMessage;
        pending.messages.set(item.id, item);
        pending.activityRevision = frame.sequence;
        break;
      }
      case "scoreboard":
        if (frame.generation !== pending.generation)
          throw Error("Incorrect scoreboard generation");
        pending.boardRevision = frame.revision;
        // The activation transaction emits the standings invalidation after all replacements.
        replacing = false;
        break;
      case "file-mapping":
      case "edits":
        pending.activityRevision = frame.sequence;
        break;
      case "workers":
        pending.workersRevision = frame.sequence;
        break;
      default:
        throw Error("Unknown analysis frame");
    }
    pending.cursor = frame.sequence;
  }
  function flush() {
    if (replay || replacing) return;
    dirty = false;
    store.setState({
      view: pending,
      connection: "Live",
      warning: undefined,
      notice,
    });
  }
  async function connect(signal: AbortSignal) {
    replay = true;
    store.setState({ connection: "Replaying" });
    const connection = new AbortController();
    const combined = AbortSignal.any([connection.signal, signal]);
    let timer: ReturnType<typeof setTimeout>;
    function arm() {
      clearTimeout(timer);
      timer = setTimeout(() => connection.abort(), 30000);
    }
    arm();
    try {
      const response = await fetch(
        base(id) + "/analysis-feed?after=" + pending.cursor,
        { signal: combined },
      );
      if (!response.ok || !response.body)
        throw Error("Analysis feed unavailable (" + response.status + ")");
      const reader = response.body
        .pipeThrough(new TextDecoderStream("utf-8", { fatal: true }))
        .getReader();
      let tail = "";
      for (;;) {
        const { done, value } = await reader.read();
        if (done) throw Error("Analysis stream ended");
        arm();
        const lines = (tail + value).split("\n");
        tail = lines.pop()!;
        for (const line of lines) if (line.trim()) apply(JSON.parse(line));
        if (dirty) flush();
      }
    } catch (e) {
      if (!signal.aborted)
        store.setState({
          connection: "Disconnected",
          warning: (e as Error).message + " · Reconnecting…",
        });
    } finally {
      clearTimeout(timer!);
      connection.abort();
    }
  }
  function start() {
    const controller = new AbortController();
    let retry: ReturnType<typeof setTimeout>,
      delay = 500;
    async function follow() {
      const before = pending.cursor;
      await connect(controller.signal);
      if (controller.signal.aborted) return;
      delay = before === pending.cursor ? Math.min(delay * 2, 10000) : 500;
      retry = setTimeout(follow, delay);
    }
    void follow();
    return () => {
      controller.abort();
      clearTimeout(retry);
    };
  }
  return { store, start, connect };
}
