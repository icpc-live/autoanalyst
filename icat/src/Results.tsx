import { Edits } from "./Timeline";
import { Entries } from "./Commentary";
import { useQuery } from "@tanstack/react-query";
import { Link, useParams, useSearchParams } from "react-router-dom";
import { base, type Model, request, segment } from "./api";
import { useData } from "./live";
import type { Run } from "./feed";
import css from "./App.module.css";

export function clock(ms: number): string {
  if (ms < 0) return "−" + clock(-ms);
  const seconds = Math.floor(ms / 1000);
  return [
    Math.floor(seconds / 3600),
    Math.floor(seconds / 60) % 60,
    seconds % 60,
  ]
    .map((n) => String(n).padStart(2, "0"))
    .join(":");
}

export function Team({ id }: { id: string }) {
  const { view, root } = useData();
  const team = view.contest?.teams.find((t) => t.id === id);
  const org = view.contest?.organizations.find(
    (o) => o.id === team?.organizationId,
  );
  return (
    <Link to={root + "teams/" + segment(id)}>
      {org?.displayName || team?.displayName || id}
    </Link>
  );
}

export function Problem({ id }: { id: string }) {
  const { view, root } = useData();
  const p = view.contest?.problems.find((p) => p.id === id);
  return (
    <Link to={root + "problems/" + segment(id)} title={p?.name}>
      <span
        style={{ borderColor: p?.color ?? undefined }}
        className={css.problem}
      >
        {p?.label ?? id}
      </span>
    </Link>
  );
}

export function Board({
  teamId,
  search = "",
}: {
  teamId?: string;
  search?: string;
}) {
  const { board, view } = useData();
  const contest = view.contest;
  if (!contest || !board) return <p>Waiting for standings…</p>;
  const rows = board.rows.filter((row) => {
    if (teamId) return row.teamId === teamId;
    const t = contest.teams.find((t) => t.id === row.teamId);
    const org = contest.organizations.find((o) => o.id === t?.organizationId);
    return [
      row.teamId,
      t?.name,
      t?.displayName,
      org?.name,
      org?.displayName,
    ].some((name) => name?.toLowerCase().includes(search.toLowerCase()));
  });
  return (
    <div className={css.scroll}>
      <table aria-label="Official standings">
        <thead>
          <tr>
            <th>Rank</th>
            <th>Team</th>
            <th>{board.scoring === "ICPC" ? "Solved" : "Score"}</th>
            <th>Penalty</th>
            {contest.problems.map((p) => (
              <th key={p.id}>
                <Problem id={p.id} />
              </th>
            ))}
          </tr>
        </thead>
        <tbody>
          {rows.map((row) => (
            <tr key={row.teamId}>
              <td>{row.rank}</td>
              <td>
                <Team id={row.teamId} />
              </td>
              <td>
                <b>{row.score}</b>
              </td>
              <td>{row.penaltyMs / 60000}</td>
              {contest.problems.map((p) => {
                const cell = row.problems.find((c) => c.problemId === p.id);
                if (!cell) return <td key={p.id}>–</td>;
                const first =
                  cell.type === "icpc" ? cell.firstToSolve : cell.firstBest;
                const accepted = cell.type === "icpc" && cell.solved;
                const attempts =
                  cell.type === "icpc"
                    ? cell.wrongAttempts +
                      Number(cell.solved) +
                      cell.pendingAttempts
                    : cell.totalAttempts;
                return (
                  <td key={p.id}>
                    <span
                      className={
                        first ? css.first : accepted ? css.good : undefined
                      }
                    >
                      {cell.type === "ioi"
                        ? cell.score
                        : accepted
                          ? "AC"
                          : cell.pendingAttempts
                            ? "Pending"
                            : attempts
                              ? "Rejected"
                              : "–"}
                      {first && " · First"}
                    </span>
                    {attempts > 0 && (
                      <small>
                        {attempts} {attempts === 1 ? "attempt" : "attempts"}
                        {cell.lastSubmitTimeMs != null &&
                          " · " + clock(cell.lastSubmitTimeMs)}
                      </small>
                    )}
                    {cell.type === "icpc" && cell.potential && (
                      <small>Possible rank {cell.potential.rank}</small>
                    )}
                  </td>
                );
              })}
            </tr>
          ))}
        </tbody>
      </table>
      {!rows.length && <p>No matching teams</p>}
    </div>
  );
}

export function Verdict({ run }: { run: Run }) {
  const r = run.result;
  if (r.type === "pending") return <span className={css.pending}>Pending</span>;
  if (r.type === "ioi") return <span>Score {r.scoreAfter}</span>;
  return (
    <span className={r.verdict.accepted ? css.good : css.bad}>
      {r.verdict.accepted
        ? "Accepted"
        : r.verdict.shortName === "WA"
          ? "Wrong Answer"
          : r.verdict.shortName}
    </span>
  );
}
export function Submission({ run }: { run: Run }) {
  const { root } = useData();
  return (
    <div className={css.line}>
      <time>{clock(run.contestTimeMs)}</time>
      <Link to={root + "submissions/" + segment(run.id)}>#{run.id}</Link>
      <Team id={run.teamId} />
      <Problem id={run.problemId} />
      <Verdict run={run} />
    </div>
  );
}

export function History({ run }: { run: Run }) {
  const { id, view } = useData();
  const revisions = useQuery({
    queryKey: [id, view.generation, "submission", run.id, run],
    queryFn: ({ signal }) =>
      request<Model["SubmissionRevision"][]>(
        base(id) + "/submissions/" + segment(run.id) + "/history",
        { signal },
      ),
  });
  return (
    <>
      <h2>Verdict history</h2>
      {revisions.error?.message}
      {revisions.data?.map((r) => (
        <div className={css.line} key={r.sequence}>
          Event {r.sequence}
          <Verdict run={r.submission} />
          {r.submission.testedTimeMs != null &&
            clock(r.submission.testedTimeMs)}
        </div>
      ))}
    </>
  );
}
export type Filter = { teamId?: string; problemId?: string };
export function Results({
  page,
}: {
  page: "teams" | "problems" | "submissions" | "scoreboard";
}) {
  const { view, root } = useData();
  const { id } = useParams();
  const [params, set] = useSearchParams();
  const search = params.get("q") ?? "";
  const contest = view.contest;
  if (!contest) return <section>Waiting for the contest…</section>;
  const team = page === "teams" && contest.teams.find((t) => t.id === id);
  const problem =
    page === "problems" && contest.problems.find((p) => p.id === id);
  const run = page === "submissions" && id && view.runs.get(id);
  if (id && !team && !problem && !run)
    return <section>Resource unavailable</section>;
  const org =
    team && contest.organizations.find((o) => o.id === team.organizationId);
  const rows = [...view.runs.values()]
    .filter(
      (r) =>
        (!team || r.teamId === id) &&
        (!problem || r.problemId === id) &&
        (!run || run.id === r.id),
    )
    .sort((a, b) => b.contestTimeMs - a.contestTimeMs);
  const solved = new Set(
    rows
      .filter((r) => r.result.type === "icpc" && r.result.verdict.accepted)
      .map((r) => r.teamId),
  ).size;
  const title = team
    ? [org && org.name, team.displayName].filter(Boolean).join(" · ")
    : problem
      ? problem.label + " · " + problem.name
      : run
        ? "Submission #" + run.id
        : page[0]!.toUpperCase() + page.slice(1);
  return (
    <section>
      <h1>{title}</h1>
      {(page === "scoreboard" || page === "teams") && (
        <>
          {!team && (
            <input
              type="search"
              placeholder="Find a team"
              aria-label="Find a team"
              value={search}
              onChange={(e) => set({ q: e.target.value }, { replace: true })}
            />
          )}
          <Board teamId={team ? team.id : undefined} search={search} />
        </>
      )}
      {page === "problems" &&
        !id &&
        contest.problems.map((p) => (
          <div className={css.line} key={p.id}>
            <Problem id={p.id} />
            <Link to={root + "problems/" + segment(p.id)}>{p.name}</Link>
          </div>
        ))}
      {(team || problem || page === "submissions") && (
        <>
          {!run && (
            <h2>
              Submissions · {rows.length}{" "}
              {problem && " · Teams solved · " + solved}
            </h2>
          )}
          {rows.map((r) => (
            <Submission key={r.id} run={r} />
          ))}
          {(team || problem) && (
            <>
              <Edits filter={team ? { teamId: id } : { problemId: id }} />
              <h2>Commentary</h2>
              <Entries filter={team ? { teamId: id } : { problemId: id }} />
            </>
          )}
          {run && <History run={run} />}
        </>
      )}
    </section>
  );
}
