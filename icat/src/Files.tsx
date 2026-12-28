import { useQuery } from "@tanstack/react-query";
import { useState } from "react";
import { Link, useSearchParams } from "react-router-dom";
import { Button, TextInput } from "@mantine/core";
import { base, HttpError, request, type Model } from "./api";
import { useData } from "./live";
import { preferences } from "./preferences";
import { clock, Team, Problem } from "./References";
import css from "./App.module.css";

function History({
  items,
  title,
}: {
  items: Model["MappingRevision"][];
  title: string;
}) {
  return (
    <>
      <h3>{title}</h3>
      {items.length === 0 && "None"}
      {items.map(({ revision, decision: d, recordedAt }) => (
        <div key={revision} className={css.line}>
          <time>{recordedAt}</time>
          <b>{d.action}</b>
          {d.problemId && <Problem id={d.problemId} />}
          {d.fromMs == null ? "Start" : clock(d.fromMs)} –{" "}
          {d.untilMs == null ? "End" : clock(d.untilMs)}
          {d.author ?? d.method} {d.algorithmVersion}
          {d.configHash && (
            <details>
              <summary>Evidence</summary>
              <code>{d.configHash}</code> {d.evidence?.join(", ")}
            </details>
          )}
        </div>
      ))}
    </>
  );
}

function Decision({ file }: { file: Model["FileView"] }) {
  const { id, view } = useData();
  const author = preferences((s) => s.author);
  const [problem, select] = useState("");
  const [from, start] = useState("");
  const [until, end] = useState("");
  const [error, setError] = useState("");
  const [busy, setBusy] = useState(false);
  const [retry, setRetry] = useState<{ url: string; body: string }>();
  function save(action: "ASSIGN" | "IGNORE" | "CLEAR") {
    const decision: Model["MappingWrite"] = {
      teamId: file.teamId,
      path: file.path,
      action,
      problemId: action === "ASSIGN" ? problem : null,
      author: author.trim(),
      fromMs: from ? Number(from) * 1000 : null,
      untilMs: until ? Number(until) * 1000 : null,
    };
    return send({
      url:
        base(id) +
        "/file-mappings/" +
        Array.from(crypto.getRandomValues(new Uint32Array(4))).join("-"),
      body: JSON.stringify(decision),
    });
  }
  async function send(payload: { url: string; body: string }) {
    setError("");
    setBusy(true);
    try {
      await request(payload.url, {
        method: "PUT",
        headers: { "Content-Type": "application/json" },
        body: payload.body,
      });
      setRetry(undefined);
    } catch (e) {
      if (e instanceof HttpError && e.status < 500) {
        setError(e.message);
        setRetry(undefined);
      } else {
        setRetry(payload);
        setError("No acknowledgement");
      }
    } finally {
      setBusy(false);
    }
  }
  const disabled =
    busy ||
    !!retry ||
    !author.trim() ||
    !!(from && until && Number(from) >= Number(until));
  return (
    <>
      <div className={css.line}>
        <TextInput
          size="xs"
          label="Analyst"
          value={author}
          onChange={(e) => preferences.setState({ author: e.target.value })}
        />
        <TextInput
          size="xs"
          type="number"
          label="From second"
          placeholder="Start"
          value={from}
          onChange={(e) => start(e.target.value)}
        />
        <TextInput
          size="xs"
          type="number"
          label="Until second"
          placeholder="End"
          value={until}
          onChange={(e) => end(e.target.value)}
        />
        <select
          aria-label="Assign problem"
          value={problem}
          onChange={(e) => select(e.target.value)}
        >
          <option value="">Select problem</option>
          {view.contest?.problems.map((p) => (
            <option key={p.id} value={p.id}>
              {p.label} · {p.name}
            </option>
          ))}
        </select>
        <Button
          size="xs"
          disabled={disabled || !problem}
          onClick={() => void save("ASSIGN")}
        >
          Assign
        </Button>
        <Button
          size="xs"
          disabled={disabled}
          color="orange"
          onClick={() => void save("IGNORE")}
        >
          Ignore
        </Button>
        <Button
          size="xs"
          disabled={disabled}
          variant="light"
          onClick={() => void save("CLEAR")}
        >
          Clear override
        </Button>
        {error && <span role="alert">{error}</span>}
        {retry && (
          <Button disabled={busy} onClick={() => void send(retry)}>
            Retry
          </Button>
        )}
      </div>
      <small>
        Leave both times empty to apply the decision to the entire file history.
        The end time is exclusive.
      </small>
      <History items={file.overrides} title="Manual history" />
      <History items={file.inferences} title="Inference history" />
    </>
  );
}

export function Files() {
  const { id, view, root, connection } = useData();
  const [params, set] = useSearchParams();
  const query = new URLSearchParams(params);
  const path = query.get("path");
  query.delete("path");
  const result = useQuery<Model["FileDirectory"]>({
    queryKey: [
      id,
      view.generation,
      "files",
      query.toString(),
      view.activityRevision,
    ],
    enabled: connection === "Live",
    placeholderData: (prev, q) =>
      prev?.generationId === view.generation &&
      q?.queryKey[3] === query.toString()
        ? prev
        : undefined,
    queryFn: async ({ signal }) => {
      const data = await request<Model["FileDirectory"]>(
        base(id) + "/files?" + query,
        { signal },
      );
      if (data.generationId !== view.generation)
        throw Error("Waiting for current generation");
      return data;
    },
  });
  const files = result.data?.files.filter((f) => !path || f.path === path);
  return (
    <section>
      <h1>Files</h1>
      {path ? (
        <Link to={root + "files"}>All files</Link>
      ) : (
        <div className={css.line}>
          <select
            aria-label="Team"
            value={params.get("teamId") ?? ""}
            onChange={(e) => {
              if (e.target.value) params.set("teamId", e.target.value);
              else params.delete("teamId");
              set(params);
            }}
          >
            <option value="">All teams</option>
            {view.contest?.teams.map((t) => (
              <option key={t.id} value={t.id}>
                {t.displayName}
              </option>
            ))}
          </select>
          <select
            aria-label="Mapping status"
            value={
              params.has("overridden")
                ? "overridden"
                : params.has("unclassified")
                  ? "unclassified"
                  : ""
            }
            onChange={(e) => {
              params.delete("overridden");
              params.delete("unclassified");
              if (e.target.value) params.set(e.target.value, "true");
              set(params);
            }}
          >
            <option value="">All mappings</option>
            <option value="unclassified">Unclassified</option>
            <option value="overridden">Overridden</option>
          </select>
        </div>
      )}
      {result.error?.message}
      {files?.length === 0 && <p>No matching files</p>}
      {files?.map((file) => {
        const edit = file.latest.observation!.edit;
        const { problemId, ignored, inferredProblemId, manual } =
          file.attribution;
        return (
          <article key={JSON.stringify([file.teamId, file.path])}>
            <div className={css.line}>
              <Team id={file.teamId} />
              <Link
                to={
                  root +
                  "files?" +
                  new URLSearchParams({ teamId: file.teamId, path: file.path })
                }
              >
                <code>{file.path}</code>
              </Link>
              <strong>
                {ignored ? (
                  "Ignored"
                ) : problemId ? (
                  <Problem id={problemId} />
                ) : (
                  "Unclassified"
                )}
              </strong>
              {manual && <span>Manual</span>}
              <time>{clock(file.latest.contestTimeMs)}</time>
              {edit.deleted ? "Deleted" : edit.lineCount + " lines"}
            </div>
            {path && (
              <>
                <p>
                  Inferred problem ·{" "}
                  {inferredProblemId ? (
                    <Problem id={inferredProblemId} />
                  ) : (
                    "Unclassified"
                  )}
                </p>
                <Decision file={file} />
              </>
            )}
          </article>
        );
      })}
    </section>
  );
}
