import { Button, TextInput, Textarea, NativeSelect } from "@mantine/core";
import { useQuery } from "@tanstack/react-query";
import { useState } from "react";
import { Link, useParams, useSearchParams } from "react-router-dom";
import { useData } from "./live";
import { base, HttpError, request, segment, type Model } from "./api";
import { preferences } from "./preferences";
import type { Message } from "./feed";
import { clock, Team, Problem, type Filter } from "./References";
import css from "./App.module.css";

export function Entry({ item }: { item: Message }) {
  const { root } = useData();
  const c = item.content;
  return (
    <article
      className={css.entry}
      data-anchor={"commentary-" + item.id + "-" + item.revision}
    >
      <div>
        <time>{clock(c.contestTimeMs)}</time>{" "}
        <b>{item.author || item.ruleId}</b>
        {c.priority === "BREAKING" && (
          <span className={css.bad}>High priority</span>
        )}
        {c.retracted ? (
          <span className={css.bad}>Withdrawn</span>
        ) : (
          item.unverified && <span className={css.pending}>Unverified</span>
        )}
        <Link to={root + "commentary/" + item.id}>
          #{item.id} · v{item.revision}
        </Link>
      </div>
      <p>
        {c.message
          .split(/(\{(?:team|problem):[^{}]+\})/g)
          .map((part, i) =>
            part.startsWith("{team:") ? (
              <Team key={i} id={part.slice(6, -1)} />
            ) : part.startsWith("{problem:") ? (
              <Problem key={i} id={part.slice(9, -1)} />
            ) : (
              part
            ),
          )}
      </p>
      {c.submissionIds.map((id) => (
        <Link key={id} to={root + "submissions/" + segment(id)}>
          Submission #{id}{" "}
        </Link>
      ))}
    </article>
  );
}
export const filters = [
  "All entries",
  "High priority",
  "Human commentary",
  "Important submissions",
  "Important events",
] as const;
export type Kind = (typeof filters)[number];
export function matches(
  item: Message,
  kind: Kind,
  { teamId, problemId }: Filter = {},
  withdrawn = false,
) {
  const c = item.content;
  if (
    (!withdrawn && c.retracted) ||
    (teamId && !c.teamIds.includes(teamId)) ||
    (problemId && !c.problemIds.includes(problemId))
  )
    return false;
  const high = c.priority === "BREAKING";
  const important =
    !!item.ruleId && c.submissionIds.length > 0 && c.priority !== "LOW";
  switch (kind) {
    case "All entries":
      return true;
    case "High priority":
      return high;
    case "Human commentary":
      return !item.ruleId;
    case "Important submissions":
      return important;
    case "Important events":
      return important || high;
  }
}
export function Entries({
  filter = {},
  withdrawn = false,
}: {
  filter?: Filter;
  withdrawn?: boolean;
}) {
  const { view } = useData();
  const rows = [...view.messages.values()]
    .filter((item) => matches(item, "All entries", filter, withdrawn))
    .reverse();
  return rows.length ? (
    rows.map((item) => <Entry key={item.id} item={item} />)
  ) : (
    <p>No matching commentary</p>
  );
}

type Draft = {
  text: string;
  priority: Model["CommentaryContent"]["priority"];
  revision?: number;
  pending?: Model["NoteWrite"];
};
export async function send(
  id: string,
  itemId: number | undefined,
  payload: Model["NoteWrite"],
) {
  const url = base(id) + "/commentary" + (itemId ? "/" + itemId : "");
  const init = {
    method: itemId ? "PUT" : "POST",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify(payload),
  };
  try {
    return await request<Message>(url, init);
  } catch (error) {
    if (error instanceof HttpError && error.status < 500) throw error;
    return request<Message>(url, init);
  }
}

export function Editor({
  item,
  previous,
}: {
  item?: Message;
  previous?: Message;
}) {
  const { id, view, board } = useData();
  const key = JSON.stringify([id, "draft", item?.id]);
  const initial = previous ?? item;
  const blank: Draft = {
    text: initial?.content.analystMessage ?? "",
    priority: initial?.content.priority ?? "NORMAL",
    revision: item?.revision,
  };
  const [draft, update] = useState<Draft>(
    () => JSON.parse(sessionStorage.getItem(key) ?? "null") ?? blank,
  );
  const author = preferences((s) => s.author);
  const [feedback, setFeedback] = useState("");
  const [busy, setBusy] = useState(false);
  const stale = draft.revision !== item?.revision;
  function save(next: Draft) {
    sessionStorage.setItem(key, JSON.stringify(next));
    update(next);
  }
  async function submit(withdraw = false) {
    const contest = view.contest!;
    const phase = contest.phase;
    const now =
      phase.type === "running"
        ? Math.min(
            contest.durationMs,
            Math.max(
              0,
              (Date.now() - Date.parse(phase.startedAt)) *
                contest.emulationSpeed,
            ),
          )
        : phase.type === "before"
          ? 0
          : contest.durationMs;
    const payload: Model["NoteWrite"] = draft.pending ?? {
      requestId: Array.from(crypto.getRandomValues(new Uint32Array(4))).join(
        "-",
      ),
      expectedRevision: draft.revision,
      author: author.trim(),
      note: withdraw
        ? null
        : {
            message: draft.text.trim(),
            contestTimeMs:
              item?.content.contestTimeMs ??
              (Number.isFinite(now) ? now : (board?.contestTimeMs ?? 0)),
            priority: draft.priority,
            submissionIds: initial?.content.submissionIds ?? [],
          },
    };
    save({ ...draft, pending: payload });
    setBusy(true);
    setFeedback("");
    try {
      const result = await send(id, item?.id, payload);
      sessionStorage.removeItem(key);
      update(
        item
          ? { ...draft, revision: result.revision, pending: undefined }
          : { text: "", priority: "NORMAL" },
      );
      setFeedback("Saved #" + result.id + " · v" + result.revision);
    } catch (error) {
      if (error instanceof HttpError && error.status < 500) {
        save({ ...draft, pending: undefined });
        setFeedback(
          error.status === 409
            ? "Revision conflict. Review the latest revision before retrying."
            : error.message,
        );
      } else setFeedback("No acknowledgement. Retry the same request.");
    } finally {
      setBusy(false);
    }
  }
  const locked = busy || !!draft.pending;
  return (
    <form
      className={css.form}
      onSubmit={(e) => {
        e.preventDefault();
        void submit();
      }}
    >
      <TextInput
        size="xs"
        required
        label="Analyst"
        value={author}
        disabled={locked}
        onChange={(e) => preferences.setState({ author: e.target.value })}
      />
      <Textarea
        size="xs"
        autosize
        minRows={1}
        maxRows={6}
        required
        label="Analyst note"
        placeholder="Use #t2 for a team or #pA for a problem"
        disabled={locked}
        value={draft.text}
        onChange={(e) => save({ ...draft, text: e.target.value })}
      />
      <NativeSelect
        size="xs"
        label="Priority"
        data={["LOW", "NORMAL", "BREAKING"]}
        disabled={locked}
        value={draft.priority}
        onChange={(e) =>
          save({ ...draft, priority: e.target.value as Draft["priority"] })
        }
      />
      <Button
        size="xs"
        type="submit"
        loading={busy}
        disabled={!view.contest || (!draft.pending && stale)}
      >
        {draft.pending
          ? "Retry"
          : !item
            ? "Post note"
            : item.content.retracted
              ? "Restore"
              : "Save revision"}
      </Button>
      {item && !item.content.retracted && (
        <Button
          type="button"
          size="xs"
          color="red"
          variant="light"
          disabled={locked || stale || !author.trim()}
          onClick={() => void submit(true)}
        >
          Withdraw
        </Button>
      )}
      {stale && !locked && (
        <Button
          size="xs"
          type="button"
          variant="light"
          onClick={() => save({ ...draft, revision: item?.revision })}
        >
          Keep draft against v{item?.revision}
        </Button>
      )}
      {feedback && <small role="status">{feedback}</small>}
    </form>
  );
}
function Detail({ item }: { item: Message }) {
  const { id } = useData();
  const history = useQuery({
    queryKey: [id, "commentary", item.id, item.revision],
    queryFn: ({ signal }) =>
      request<Message[]>(base(id) + "/commentary/" + item.id + "/history", {
        signal,
      }),
  });
  const previous = history.data
    ?.slice()
    .reverse()
    .find((m) => !m.content.retracted);
  return (
    <>
      <Entry item={item} />
      {!item.ruleId && (!item.content.retracted || previous) && (
        <Editor
          key={item.id + "-" + !!item.content.retracted}
          item={item}
          previous={item.content.retracted ? previous : undefined}
        />
      )}
      <h2>Revision history</h2>
      {history.error?.message}
      {history.data?.map((m) => (
        <Entry key={m.revision} item={m} />
      ))}
    </>
  );
}
export function Commentary() {
  const { view } = useData();
  const { id } = useParams();
  const [query, set] = useSearchParams();
  const withdrawn = query.get("withdrawn") === "true";
  const item = view.messages.get(Number(id));
  return (
    <section>
      <h1>Commentary</h1>
      {id ? (
        item ? (
          <Detail item={item} />
        ) : (
          <p>Waiting for commentary #{id}</p>
        )
      ) : (
        <>
          <Editor />
          <label>
            <input
              type="checkbox"
              checked={withdrawn}
              onChange={() => set({ withdrawn: String(!withdrawn) })}
            />{" "}
            Show withdrawals
          </label>
          <Entries withdrawn={withdrawn} />
        </>
      )}
    </section>
  );
}
