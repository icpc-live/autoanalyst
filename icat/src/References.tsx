import { Link } from "react-router-dom";
import { segment } from "./api";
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
export type Filter = { teamId?: string; problemId?: string };
