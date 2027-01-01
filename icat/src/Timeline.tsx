import { Activity } from "./Activity";
import { useQuery } from "@tanstack/react-query";
import { Link, useSearchParams } from "react-router-dom";
import { base, request, segment, type Model } from "./api";
import { useData } from "./live";
import { clock, Team, Problem, Verdict, type Filter } from "./References";
import { Entry } from "./Commentary";
import css from "./App.module.css";

export function useTimeline(
  filters: Filter & {
    fromMs?: string;
    untilMs?: string;
    includeRetracted?: string;
  },
  enabled = true,
) {
  const { id, view, connection } = useData();
  const query = new URLSearchParams();
  for (const [key, value] of Object.entries(filters))
    if (value) query.set(key, value);
  return useQuery({
    queryKey: [
      id,
      view.generation,
      "timeline",
      query.toString(),
      view.activityRevision,
    ],
    enabled: enabled && connection === "Live" && !!view.contest,
    gcTime: 0,
    queryFn: async ({ signal }) => {
      const result = await request<Model["Timeline"]>(
        base(id) + "/timeline?" + query,
        { signal },
      );
      if (result.generationId !== view.generation)
        throw Error("Waiting for current generation");
      return result.items;
    },
  });
}

export function Events({ items }: { items: Model["TimelineItem"][] }) {
  const { root } = useData();
  if (!items.length) return <p>No matching activity</p>;
  return items.map((item) => {
    const edit = item.observation?.edit;
    const problem = item.observation?.attribution?.problemId;
    const run = item.submission?.submission;
    if (item.commentary) return <Entry key={item.id} item={item.commentary} />;
    return (
      <div className={css.line} key={item.id}>
        <time>{clock(item.contestTimeMs)}</time>
        {edit && (
          <>
            <Team id={edit.teamId} />
            {problem && <Problem id={problem} />}
            {item.observation?.attribution?.ignored && "Ignored"}
            <Link
              to={
                root +
                "files?" +
                new URLSearchParams({ teamId: edit.teamId, path: edit.path })
              }
            >
              <code>{edit.path}</code>
            </Link>
            {edit.deleted ? "Deleted" : edit.autosavedAt ? "Autosave" : null}
            <span>
              +{edit.linesAdded} −{edit.linesRemoved}
            </span>
          </>
        )}
        {run && (
          <>
            <Team id={run.teamId} />
            <Problem id={run.problemId} />
            <Link to={root + "submissions/" + segment(run.id)}>#{run.id}</Link>
            <Verdict run={run} />
          </>
        )}
      </div>
    );
  });
}
export function Edits({ filter }: { filter: Filter }) {
  const { root } = useData();
  const timeline = useTimeline(filter);
  const rows = timeline.data?.filter((item) => item.observation);
  return (
    <>
      <h2>Editing activity</h2>
      <Activity filters={filter} />
      {timeline.error?.message}
      {rows && (
        <>
          <Link to={root + "timeline?" + new URLSearchParams(filter)}>
            {rows.length} edits ·{" "}
            {new Set(rows.map((r) => r.observation!.edit.teamId)).size} teams ·
            Open timeline
          </Link>
          <Events items={rows} />
        </>
      )}
    </>
  );
}
export function Timeline({ edits = false }: { edits?: boolean }) {
  const { view } = useData();
  const [params, set] = useSearchParams();
  const filters = Object.fromEntries(params);
  const timeline = useTimeline(filters);
  function change(key: string, value: string) {
    if (value) params.set(key, value);
    else params.delete(key);
    set(params);
  }
  return (
    <section>
      <h1>{edits ? "Editing activity" : "Contest timeline"}</h1>
      <div className={css.line}>
        <select
          aria-label="Team"
          value={filters.teamId ?? ""}
          onChange={(e) => change("teamId", e.target.value)}
        >
          <option value="">All teams</option>
          {view.contest?.teams.map((t) => (
            <option key={t.id} value={t.id}>
              {t.id} · {t.displayName}
            </option>
          ))}
        </select>
        <select
          aria-label="Problem"
          value={filters.problemId ?? ""}
          onChange={(e) => change("problemId", e.target.value)}
        >
          <option value="">All problems</option>
          {view.contest?.problems.map((p) => (
            <option key={p.id} value={p.id}>
              {p.label} · {p.name}
            </option>
          ))}
        </select>
        <select
          aria-label="Group"
          value={filters.groupId ?? ""}
          onChange={(e) => change("groupId", e.target.value)}
        >
          <option value="">All groups</option>
          {view.contest?.groups.map((group) => (
            <option key={group.id} value={group.id}>
              {group.name}
            </option>
          ))}
        </select>
        {["fromMs", "untilMs"].map((key, i) => (
          <label key={key}>
            {i ? "Until" : "From"}{" "}
            <input
              type="number"
              aria-label={i ? "Until minute" : "From minute"}
              placeholder="min"
              style={{ width: 74 }}
              value={filters[key] ? Number(filters[key]) / 60000 : ""}
              onChange={(e) =>
                change(
                  key,
                  e.target.value
                    ? String(Math.round(Number(e.target.value) * 60000))
                    : "",
                )
              }
            />
          </label>
        ))}
        {edits && (
          <select
            aria-label="Bucket width"
            value={filters.bucketMs ?? "60000"}
            onChange={(e) => change("bucketMs", e.target.value)}
          >
            <option value="60000">1 minute</option>
            <option value="300000">5 minutes</option>
            <option value="900000">15 minutes</option>
          </select>
        )}
        {!edits && (
          <label>
            <input
              type="checkbox"
              checked={filters.includeRetracted === "true"}
              onChange={(e) =>
                change("includeRetracted", String(e.target.checked))
              }
            />{" "}
            Show withdrawals
          </label>
        )}
      </div>
      {timeline.error?.message}
      {edits && <Activity filters={filters} />}
      {timeline.data && (
        <Events items={timeline.data.filter((t) => !edits || t.observation)} />
      )}
    </section>
  );
}
