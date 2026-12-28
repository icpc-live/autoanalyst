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

export function Contest() {
  const id = useParams().contestId!;
  const { toggleColorScheme } = useMantineColorScheme();
  const status = useQuery({
    queryKey: [id, "status"],
    queryFn: ({ signal }) =>
      request<Model["ContestStatus"]>(base(id) + "/status", { signal }),
    refetchInterval: 5000,
  });
  const root = "/contests/" + segment(id) + "/";
  return (
    <div className={styles.shell}>
      <header>
        <strong>
          <RadioTower size={20} /> iCAT
        </strong>
        <span>{id}</span>
        <nav>
          <NavLink to={root + "status"}>Status</NavLink>
        </nav>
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
      <main>
        <Routes>
          <Route
            path="*"
            element={
              status.data ? (
                <Status data={status.data} />
              ) : (
                <p>Loading contest…</p>
              )
            }
          />
        </Routes>
      </main>
    </div>
  );
}
