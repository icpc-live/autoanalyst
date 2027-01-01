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
  const ops = data.operations;
  return (
    <section>
      <h1>Contest status</h1>
      <dl>
        <dt>Database</dt>
        <dd>{data.databaseAvailable ? "Connected" : "Unavailable"}</dd>
        <dt>Active generation</dt>
        <dd>{data.activeGenerationId ?? "Waiting for activation"}</dd>
        <dt>Staged generation</dt>
        <dd>
          {data.stagedGeneration ? (
            <>
              {" "}
              {data.stagedGeneration.id} · Boundary{" "}
              {data.stagedGeneration.boundarySequence} · Buffered{" "}
              {data.stagedGeneration.bufferedCount ?? 0}
            </>
          ) : (
            "None"
          )}
        </dd>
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
              {sync.discrepancyAgeMs != null &&
                ` · ${sync.discrepancyAgeMs} ms old`}
            </dd>
            <dt>Last observed change</dt>
            <dd>{sync.lastUpdateAt ?? "None yet"}</dd>
            <dt>Last successful upstream check</dt>
            <dd>{sync.lastSuccessfulCheckAt ?? "None yet"}</dd>
          </>
        )}
        {ops && (
          <>
            <dt>Active scoreboard</dt>
            <dd>
              {ops.scoreboardRevision != null
                ? `Revision ${ops.scoreboardRevision} · Through ${ops.scoredThrough} of ${ops.activeThrough}`
                : "Waiting for activation"}
            </dd>
            <dt>Submission sources</dt>
            <dd>
              {ops.downloadingSources} downloading · {ops.failedSources} failed
              · {ops.artifactBytes} bytes stored
            </dd>
            <dt>Latest accepted edit batch</dt>
            <dd>
              {ops.latestBatch
                ? `${ops.latestBatch} · ${ops.latestBatchAt}`
                : "None yet"}
            </dd>
          </>
        )}
        {data.release && (
          <>
            <dt>API commit</dt>
            <dd>{data.release.application}</dd>
            <dt>Packaged configuration</dt>
            <dd>{data.release.configuration}</dd>
            <dt>live-v3 commit</dt>
            <dd>{data.release.liveV3}</dd>
          </>
        )}
      </dl>
    </section>
  );
}

export function WorkerStatus({
  directory,
}: {
  directory: Model["WorkerDirectory"];
}) {
  const missing = directory.requiredWorkers.filter(
    (id) => !directory.sessions.some((s) => s.workerId === id),
  );
  return (
    <>
      <p>Required workers · {directory.requiredWorkers.join(", ") || "None"}</p>
      {missing.length > 0 && (
        <Alert role="alert" color="red">
          Missing required workers · {missing.join(", ")}
        </Alert>
      )}
      {directory.sessions.map((session) => {
        const progress = session.progress;
        const gap = progress?.incomplete[0];
        return (
          <section key={session.sessionId}>
            <h2>{session.workerId}</h2>
            {session.heartbeatOverdue && (
              <Alert role="alert" color="red">
                Heartbeat overdue · Check the worker before replacing its
                session
              </Alert>
            )}
            <p>
              {session.scoreboard && "Scoreboard · "}
              {session.rules
                .map((rule) => rule.ruleId + " " + rule.version)
                .join(", ")}
            </p>
            <p>
              Session {session.sessionId} · Last heartbeat{" "}
              {session.lastHeartbeatAt}
            </p>
            <p>
              Receiving generation {session.generationId ?? "—"} · Through{" "}
              {session.receivedThrough}
            </p>
            {progress && (
              <p>
                Generation {progress.generationId} · Committed{" "}
                {progress.committedThrough} of {progress.headSequence} · Lag{" "}
                {progress.lag}
                {gap &&
                  ` · First incomplete range ${gap.fromSequence}–${gap.throughSequence}`}
              </p>
            )}
          </section>
        );
      })}
    </>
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
      {workers.data && <WorkerStatus directory={workers.data} />}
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
