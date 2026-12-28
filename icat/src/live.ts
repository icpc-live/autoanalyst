import { createContext, useContext, useEffect, useMemo } from "react";
import { useQuery } from "@tanstack/react-query";
import { useStore } from "zustand";
import { base, request, segment, type Model } from "./api";
import { createFeed, type Snapshot } from "./feed";

export function useLive(id: string) {
  const feed = useMemo(() => createFeed(id), [id]);
  useEffect(() => feed.start(), [feed]);
  const { view, connection, warning, notice } = useStore(feed.store);
  const board = useQuery({
    ...standings(id, view),
    placeholderData: (previous) =>
      previous?.generationId === view.generation ? previous : undefined,
    enabled: !!view.boardRevision && connection === "Live",
  });
  return {
    id,
    root: "/contests/" + segment(id) + "/",
    view,
    connection,
    warning,
    notice,
    board: board.data,
    boardError: board.error,
  };
}

// Scoped keys isolate delayed responses, even when two generations share a revision.
export function standings(id: string, { generation, boardRevision }: Snapshot) {
  return {
    queryKey: [id, generation, "scoreboard", boardRevision],
    queryFn: async ({ signal }: { signal: AbortSignal }) => {
      const board = await request<Model["Scoreboard"]>(
        base(id) + "/scoreboard",
        { signal },
      );
      if (board.generationId !== generation || board.revision < boardRevision)
        throw Error("Waiting for current standings");
      return board;
    },
    gcTime: 0,
    refetchInterval: (query: { state: { error: Error | null } }) =>
      query.state.error ? 3000 : (false as const),
  };
}
export type Live = ReturnType<typeof useLive>;
export const Data = createContext<Live | null>(null);
export const useData = () => useContext(Data)!;
