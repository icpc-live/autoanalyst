import { lazy, Suspense } from "react";
import { useQuery } from "@tanstack/react-query";
import { base, request, type Model } from "./api";
import { useData } from "./live";
import { Team, Problem, clock } from "./References";
import css from "./App.module.css";

const Chart = lazy(() => import("./Chart"));

export function Activity({
  filters,
  compact = false,
  paused = false,
}: {
  filters: Record<string, string | undefined>;
  compact?: boolean;
  paused?: boolean;
}) {
  const { id, view, connection } = useData();
  const params = new URLSearchParams();
  for (const key of [
    "teamId",
    "problemId",
    "groupId",
    "fromMs",
    "untilMs",
    "bucketMs",
  ]) {
    const value = filters[key];
    if (value) params.set(key, value);
  }
  const result = useQuery<Model["ActivityReport"]>({
    queryKey: [
      id,
      view.generation,
      "activity",
      params.toString(),
      view.activityRevision,
    ],
    enabled: !paused && connection === "Live",
    gcTime: 0,
    placeholderData: (old, q) =>
      old?.generationId === view.generation &&
      q?.queryKey[3] === params.toString()
        ? old
        : undefined,
    queryFn: async ({ signal }) => {
      const data = await request<Model["ActivityReport"]>(
        base(id) + "/activity?" + params,
        { signal },
      );
      if (data.generationId !== view.generation)
        throw Error("Waiting for current generation");
      return data;
    },
  });
  const report = result.data;
  if (!report) return <p>{result.error?.message ?? "Loading activity…"}</p>;
  const stats = report.totals;
  return (
    <>
      <div className={css.metrics}>
        <span>
          Active teams <b>{stats.activeTeams}</b>
        </span>
        <span>
          Edits <b>{stats.edits}</b>
        </span>
        <span>
          Lines{" "}
          <b>
            +{stats.linesAdded} −{stats.linesRemoved}
          </b>
        </span>
        <span>
          Submissions <b>{stats.submissions}</b>
        </span>
        <span>
          Accepted runs <b>{stats.accepted}</b>
        </span>
      </div>
      <Suspense fallback={<p>Loading chart…</p>}>
        <Chart
          report={report}
          duration={view.contest?.durationMs ?? 0}
          compact={compact}
        />
      </Suspense>
      {!compact && (
        <div className={css.scroll}>
          <table aria-label="Activity by team and problem">
            <thead>
              <tr>
                <th>Team</th>
                <th>Problem</th>
                <th>Edits</th>
                <th>Last edit</th>
                <th>Submitted</th>
                <th>Accepted runs</th>
                <th>Rejected</th>
                <th>Pending</th>
              </tr>
            </thead>
            <tbody>
              {report.cells.map(
                ({ teamId, problemId, counts: c, latestUnsolved }) => (
                  <tr key={JSON.stringify([teamId, problemId])}>
                    <td>
                      <Team id={teamId} />
                    </td>
                    <td>
                      {problemId ? <Problem id={problemId} /> : "Unclassified"}
                      {latestUnsolved && <small>Latest unsolved</small>}
                    </td>
                    <td>{c.edits}</td>
                    <td>
                      {c.latestEditMs == null ? "–" : clock(c.latestEditMs)}
                    </td>
                    <td>{c.submissions}</td>
                    <td>{c.accepted}</td>
                    <td>{c.rejected}</td>
                    <td>{c.pending}</td>
                  </tr>
                ),
              )}
            </tbody>
          </table>
        </div>
      )}
    </>
  );
}
