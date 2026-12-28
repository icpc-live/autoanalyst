import { Files } from "./Files";
import { Workspace } from "./Workspace";
import { Reading } from "./Reading";
import { Timeline } from "./Timeline";
import { Commentary } from "./Commentary";
import { Results } from "./Results";
import { Data, useLive, useData } from "./live";
import { ActionIcon, Alert, useMantineColorScheme } from "@mantine/core";
import { useQuery } from "@tanstack/react-query";
import { Moon, RadioTower } from "lucide-react";
import { NavLink, Route, Routes, useParams } from "react-router-dom";
import { base, request, segment, type Model } from "./api";
import styles from "./App.module.css";

export function Status({ data }: { data: Model["ContestStatus"] }) {
  const sync = data.synchronization;
  return (
    <section>
      <h1>Contest status</h1>
      <dl>
        <dt>Database</dt>
        <dd>{data.databaseAvailable ? "Connected" : "Unavailable"}</dd>
        <dt>Active generation</dt>
        <dd>{data.activeGenerationId ?? "Waiting for activation"}</dd>
        <dt>Staged generation</dt>
        <dd>{data.stagedGeneration?.id ?? "None"}</dd>
        <dt>History</dt>
        <dd>{data.historyRestricted ? "Restricted" : "Available"}</dd>
        {sync && (
          <>
            <dt>Synchronization</dt>
            <dd>
              {sync.phase} · {sync.elapsedMs} ms{" "}
              {sync.requestFailed && "· Request failed"}
            </dd>
            <dt>Discrepancies</dt>
            <dd>
              {sync.discrepancies} ({sync.persistent} persistent){" "}
              {sync.sample.join(", ")}
            </dd>
          </>
        )}
      </dl>
    </section>
  );
}

function Workers() {
  const { id, view } = useData();
  const workers = useQuery({
    queryKey: [id, "workers", view.workersRevision],
    queryFn: ({ signal }) =>
      request<Model["WorkerDirectory"]>(base(id) + "/workers", { signal }),
    refetchInterval: 5000,
  });
  return (
    <section>
      <h1>Workers</h1>
      {workers.error?.message}
      {workers.data && (
        <>
          <p>
            Required workers ·{" "}
            {workers.data.requiredWorkers.join(", ") || "None"}
          </p>
          {workers.data.sessions.map((session) => (
            <p key={session.sessionId}>
              <strong>{session.workerId}</strong> ·{" "}
              {session.scoreboard && "Scoreboard · "}
              {session.rules.map((rule) => rule.ruleId).join(", ")} · Through{" "}
              {session.receivedThrough} · Last heartbeat{" "}
              {session.lastHeartbeatAt}
            </p>
          ))}
        </>
      )}
    </section>
  );
}

export function Contest() {
  const id = useParams().contestId!;
  const live = useLive(id);
  const { toggleColorScheme } = useMantineColorScheme();
  const status = useQuery({
    queryKey: [id, "status"],
    queryFn: ({ signal }) =>
      request<Model["ContestStatus"]>(base(id) + "/status", { signal }),
    refetchInterval: 5000,
  });
  const root = "/contests/" + segment(id) + "/";
  return (
    <Data.Provider value={live}>
      <div className={styles.shell}>
        <header>
          <strong>
            <RadioTower size={20} /> iCAT
          </strong>
          <span>{live.view.contest?.name ?? id}</span>
          <nav>
            <NavLink to={root} end>
              Workspace
            </NavLink>
            {[
              "commentary",
              "scoreboard",
              "teams",
              "problems",
              "submissions",
            ].map((p) => (
              <NavLink key={p} to={root + p}>
                {p[0]!.toUpperCase() + p.slice(1)}
              </NavLink>
            ))}
            <NavLink to={root + "timeline"}>Timeline</NavLink>
            <NavLink to={root + "activity"}>Activity</NavLink>
            <NavLink to={root + "files"}>Files</NavLink>
            <NavLink to={root + "status"}>Status</NavLink>
          </nav>
          <span
            className={
              live.connection === "Live" ? styles.good : styles.pending
            }
            role="status"
          >
            {live.connection}
          </span>
          <span className={styles.reader} aria-live="polite">
            {live.notice}
          </span>
          <ActionIcon
            variant="subtle"
            color="gray"
            aria-label="Toggle color scheme"
            onClick={() => toggleColorScheme()}
          >
            <Moon size={17} />
          </ActionIcon>
        </header>
        {status.error && (
          <Alert color="red" role="alert">
            {status.error.message}
          </Alert>
        )}
        {[
          live.warning,
          live.boardError?.message,
          status.data?.stagedGeneration &&
            "Rebuilding contest · Results may be out of date",
          status.data?.historyRestricted && "History restricted",
        ].map(
          (text) =>
            text && (
              <Alert role="alert" color="yellow" key={text}>
                {text}
              </Alert>
            ),
        )}
        <main>
          <Reading>
            <Routes>
              <Route path="files" element={<Files />} />
              <Route index element={<Workspace key={id} />} />
              <Route path="timeline" element={<Timeline />} />
              <Route path="activity" element={<Timeline edits />} />
              <Route path="commentary/:id?" element={<Commentary />} />
              {(
                ["scoreboard", "teams", "problems", "submissions"] as const
              ).map((p) => (
                <Route
                  key={p}
                  path={p + "/:id?"}
                  element={<Results page={p} />}
                />
              ))}
              <Route
                path="*"
                element={
                  status.data ? (
                    <>
                      <Status data={status.data} />
                      <Workers />
                    </>
                  ) : (
                    <p>Loading contest…</p>
                  )
                }
              />
            </Routes>
          </Reading>
        </main>
      </div>
    </Data.Provider>
  );
}
