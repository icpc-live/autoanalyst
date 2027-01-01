# AutoAnalyst v3

AutoAnalyst helps programming contest analysts follow submissions, standings and team activity, write commentary and share updates with a broadcast.

**The rewrite is underway on `autoanalyst-v3`.** The API can ingest CLICS from a file or HTTP, poll native full-reload sources, stage a generation in PostgreSQL and stream it to independent Katalyzer processes. The API tracks durable worker progress and activates contest reads when the required work and scoreboard are complete. The internal [analysis feed](#follow-the-analysis-feed) streams contest updates, automatic commentary, analyst notes, revisions and retractions. Broadcast clients can follow [external CLICS commentary](#receive-broadcast-commentary). For the existing application, see [master](https://github.com/icpc-live/autoanalyst/tree/master).

## How the components fit together

The AutoAnalyst API ingests a contest through live-v3, stores its history in PostgreSQL and provides replayable feeds. Katalyzer computes standings and automatic commentary. Code Analyzer tracks edits from team backups. Analysts use iCAT to explore the contest and contribute notes. Broadcast clients receive commentary through the existing CLICS interface.

- [Design](docs/autoanalyst-api-design.md) covers the component contracts, replay and recovery guarantees.
- [Implementation plan](docs/implementation-plan.md) tracks milestones, verification steps and planned build commands.
- [Repository guide](AGENTS.md) describes the development workflow.
- [Release and deployment guide](deploy/OPERATIONS.md) covers offline installation, individual updates and rollback with Compose or native processes.
- [Single-host rehearsal](docs/contest-rehearsal.md) explains how to run `./gradlew :api:contestRehearsal` and records the worker upgrade and recovery checks.
- [Recovery runbook](docs/generation-recovery.md) covers a runaway rule or oversized generation.

## iCAT

Compare [legacy and v3 screenshots](docs/icat/README.md) of the workspace, scoreboard, problem and team pages on the same contest.

Run `./gradlew :icat:build`. Set `icatDirectory` in `api.yaml` to the absolute path of `icat/build/dist` (or a copy containing only these public files). Open `http://127.0.0.1:8100/icat/contests/practice/status` with the configured contest ID. Leave the setting out to run the API alone.

Use `/icat/contests/practice/` for the live workspace. Choose a preset, drag tabs or splitters to arrange panels, and save a named layout in this browser. Pause affects only the selected panel. Pins, reading positions and unfinished notes stay in the tab. The analyst name is a display label. Open a commentary revision link to review history or edit, withdraw and restore a human message. New notes and corrections go to broadcast immediately.

For development, use `./gradlew :icat:npmInstall` and `sh icat/node.sh run dev`. Open the same path on the Vite port. Set `ICAT_API` to change the proxy target from `http://127.0.0.1:8100`. The build downloads checksum-pinned Node 22.22.0 with npm 10.9.4 on macOS or Linux. `./gradlew generateApiTypes` exports OpenAPI from a disposable API process and replaces `icat/src/generated.d.ts`. Review and commit this file. `./gradlew :icat:checkApiTypes` compares without writing. Backend tasks such as `:api:test` need no Node installation.

## Build

The release rehearsal in `e2eTest` needs Git and Python 3.9+ on a POSIX host. It uses disposable repositories, PostgreSQL and native distributions. Docker is optional for development. From a clean commit, run `./gradlew -PcontestConfig=/path/to/config releaseBundle` to build `build/releases/autoanalyst-bundle.zip` for a separately committed configuration.

Set `JAVA_HOME` to a JDK 21 installation and run the wrapper from the repository root.

```sh
./gradlew --version
./gradlew build
```

The first run downloads Gradle, plugins and dependencies. Use `./gradlew test` for unit tests and `./gradlew integrationTest` for database and packaged process tests. Both run during `check` and `build`, along with `./gradlew e2eTest`. The browser task installs Playwright’s Chromium headless shell on first use. It starts the packaged API and Katalyzer, serves the production iCAT bundle and checks the [reference contest](#reference-contest). Browser failures retain traces under `icat/build/playwright/`. Run `./gradlew lint` to check Kotlin compilation and style plus ESLint, TypeScript and Prettier or `./gradlew format` to apply ktlint and Prettier fixes. [CI](.github/workflows/build.yml) runs the build on every push and retains test reports for seven days.

Integration tests start a temporary PostgreSQL 18.7 server through Zonky on Linux x86-64 or Apple Silicon. Run as a regular user with an executable temporary directory. Each test gets an isolated database cloned from a prepared template or, for fresh startup tests, from PostgreSQL's empty template. All connections stay on loopback. The source retry test uses `curl` with `--fail-with-body`. Tests need no Docker, local database installation or contest credentials.

Register each module in [settings.gradle.kts](settings.gradle.kts). Applying `alias(libs.plugins.kotlin.jvm)` in a module's `plugins` block selects the shared Java 21 toolchain and Kotlin test setup on JUnit Platform. Pin library and plugin versions in the [version catalog](gradle/libs.versions.toml).

The build resolves live-v3 [`4db3b0c158`](https://github.com/icpc/live-v3/commit/4db3b0c158615927499b23172a3906bbbe507d16) through JitPack. To test a local checkout, use `./gradlew -PliveV3Path=/path/to/live-v3 build`. The composite substitutes CDS core and all three packaged plugins together. The included build can download its own JDK 17 toolchain. Keep `JAVA_HOME` on JDK 21.

## Run the API

Copy the [example configuration](examples/config) into a separate contest configuration directory. Set `database` in [api.yaml](examples/config/api.yaml) to a dedicated PostgreSQL database and a role that can create tables in its empty `public` schema. Mount the role's password in a nonempty text file outside Git and set `passwordFile` to its path. Relative paths resolve against the YAML file. The API reads the password once, stripping trailing line endings.

From the root, substitute your directory for `/path/to/contest`, copy the reference feed next to the example CDS settings and run the packaged server. Use a fresh rehearsal database because the canonical schema changed in M7.1d.

```sh
cp tests/e2e/contest.ndjson /path/to/contest/cds/contest.ndjson
./gradlew :api:installDist
api/build/install/api/bin/api validate-config --config /path/to/contest
api/build/install/api/bin/api serve --config /path/to/contest
```

Both commands read [common.yaml](examples/config/common.yaml) and [api.yaml](examples/config/api.yaml) once from the selected directory. Use exact YAML field names and one mapping per file. Duplicate keys, unknown fields, anchors and environment substitutions are rejected. Validation checks settings and files offline. Invalid configuration exits with code 2.

Both commands load native live-v3 configuration when `ingestion` is present. Omitting it skips ingestion. Only `serve` reads the contest events. Use one source without emulation or previous days. Keep local files unchanged during startup.

- `settingsFile` selects a [CDS source](examples/config/cds/settings.json). For a local CLICS replay, set `source` to the NDJSON path relative to the settings file and set both `eventFeedPath` and `eventFeedName` to empty strings. For a connected contest use [HTTP CLICS](#follow-a-clics-server) or [full reloads](#poll-a-full-reload-source).
- For credential fields, use references such as `"$creds.password"` and set `credentialsFile` to a mounted JSON object mapping names such as `password` to strings. Keep that file outside Git.
- `tuningFiles` lists [native rule arrays](examples/config/cds/advanced.json) in application order. Rules run on native metadata in order. A change to the effective configuration replaces a staged generation even when the resulting labels are identical. Keep secrets out of tuning files.

Before binding either port, `serve` initializes an empty schema from [schema.sql](api/src/main/resources/schema.sql) or checks the existing Flyway history and applies pending contest upgrades. A database connection or listener startup failure exits with code 1. Flyway failures exit with code 3. If history validation fails, check the deployed branch and [schema lifecycle](docs/autoanalyst-api-design.md#schema-lifecycle) before restarting. Never reset a contest database.

The examples bind to loopback. In another terminal, check the internal listener.

```sh
curl -i http://127.0.0.1:8100/health/live
curl -i http://127.0.0.1:8100/health/ready
```

Liveness returns HTTP 200 while the API is serving requests. Readiness requires both listeners, a working database connection and, with ingestion enabled, successful first activation. Expect HTTP 503 until you [start Katalyzer](#run-katalyzer) and it completes the initial work. A temporary database outage returns 503 on readiness while liveness stays at 200. The external listener on port 8099 serves only the three read-only commentary routes.

The packaged server writes JSON logs to stdout. For readable local logs use `./gradlew :api:run --args="serve --config /path/to/contest"`. Ctrl+C or SIGTERM shuts down both listeners and closes the pool. The shared `shutdownGracePeriod` in `common.yaml` defaults to 30 seconds. `api.yaml` can override it for the two API listeners.

See [operator diagnostics and restart policies](deploy/OPERATIONS.md#monitor-a-running-site) for the log events and exit codes. iCAT's Status page reports received and committed positions separately, highlights missing or overdue workers and shows the active scoreboard revision, buffered input, source counts and latest accepted edit batch. The API reports its packaged revisions when installed by the release tool. Git capture backlog remains in Code Analyzer logs.

## Internal API

Open [Swagger UI](http://127.0.0.1:8100/swagger) on the running internal server. It loads the [generated OpenAPI 3.1 document](http://127.0.0.1:8100/api/v1/openapi.json) and all its assets locally. Try the status request with the contest ID from `common.yaml`.

```sh
curl http://127.0.0.1:8100/api/v1/contests/practice/status
```

```json
{"contestId":"practice","databaseAvailable":true}
```

The status response stays readable during a database outage and reports `databaseAvailable: false`. A different contest ID returns HTTP 404 with code `contest_not_found`. Status, documentation and worker routes are internal only.

### Follow a CLICS server

For CLICS 2023-06 over HTTP, use the contest API root as `source` and omit the local file overrides in `cds/settings.json`.

```json
{"type":"clics","feeds":[{"source":"https://example.invalid/api","contestId":"practice","feedVersion":"2023_06"}]}
```

The API opens the native event feed while fetching one REST target from `/contests/{contestId}` and its `state`, `teams`, `problems`, `judgement-types`, `submissions` and `judgements` resources. While synchronizing, `/health/ready` returns 503, discovery returns an empty list and `/status` reports progress in `synchronization`. A failed initial target request or [startup timeout](docs/autoanalyst-api-design.md#clics-replay-compatibility) stops the process with code 4 for immediate investigation. Configure `initialDataTimeout` (120s), `inactivityTimeout` (10s) and `consistencyCheckInterval` (60s) in [api.yaml](examples/config/api.yaml).

During live operation, status reports discrepancy counts, a sample of affected resources and the age of the mismatch. `persistent` counts resources differing in consecutive successful checks. `requestFailed` distinguishes a failed REST check. Check the upstream server and feed before deciding whether to rebuild. Live diagnostics never trigger an automatic rebuild. An explicit thaw allows a fresh REST read to reconcile previously hidden results.

### Poll a full-reload source

The API calls the native plugin's `loadOnce()` for PCMS (`pcms`) and Codeforces (`cf`). The first complete load establishes a private generation. A failed load leaves the previous state intact and sets `synchronization.requestFailed`. Polling retries after `synchronization.fullReloadInterval` (default 5s). The two CLICS failure timers do not apply. The PCMS plugin caches its standings XML for five seconds.

To run the local PCMS example, copy [pcms.xml](tests/e2e/pcms.xml) beside `cds/settings.json` and replace the contents of the settings file with the following JSON.

```json
{"type":"pcms","source":"pcms.xml"}
```

Set `ingestion.tuningFiles` to `[cds/advanced.json]` so the example uses label A for problem `bridges`. Each successful poll appends only changed resources to the same generation. Submissions missing from a complete snapshot become hidden and can reappear on a later poll. A source without a supported completion policy fails configuration validation.

### Replay a staged generation

For local files, `serve` validates the NDJSON events and collects the native updates before opening the listeners. It commits a complete private generation in one transaction. An unchanged normalized replay reuses the generation and its cursors. A changed replay replaces the staged generation and marks the old one `aborted`. A failed import leaves the previous generation intact. After activation, a different replay or changed tuning triggers a [replacement](#rebuild-a-contest).

`GET /generations` lists the newest generation first. Use the `id` of the `staged` or `active` entry in both following requests. This example assumes a fresh database.

```sh
base=http://127.0.0.1:8100/api/v1/contests/practice
curl "$base/generations"
curl "$base/generations/1"
curl -N "$base/generations/1/event-feed?after=2"
```

The `application/x-ndjson` feed starts at sequence 1 by default. `after` skips positions through the last applied sequence. [Update frames](api/src/test/resources/contracts/v1/worker-run.json) carry a complete resource replacement. The [final marker](api/src/test/resources/contracts/v1/sync-complete.json) repeats the generation's `throughSequence` and closes this finite stream. An end-of-file before the marker is a failed replay. A cursor at the boundary returns the marker alone. Invalid or future cursors return HTTP 400, unknown generations 404 and aborted feeds 410.

Each request captures a fixed, committed upper sequence, including for a connected source. To read later updates, reconnect at the last applied position. While staged, `throughSequence` stays at `boundarySequence`. Later inputs accumulate in `bufferedCount`. After activation, `throughSequence` includes those inputs and the marker includes `boundarySequence` whenever the two positions differ.

The reference file produces five updates with the pinned loader. It can coalesce intermediate submissions and verdicts during preload. The log contains only observed changes. Runs submitted at or after the effective freeze stay pending until the source explicitly reports thaw. The API then re-reads the file for the current verdicts. Finalization alone leaves these runs pending.

The first line returned for `after=2` in this example is the accepted submission by South.

```jsonl
{"type":"update","sequence":3,"data":{"type":"run.v1","id":"102","teamId":"2","problemId":"bridges","contestTimeMs":420000,"testedTimeMs":425000,"languageId":"cpp","accountId":null,"isHidden":false,"result":{"type":"icpc","verdict":{"shortName":"AC","addsPenalty":false,"accepted":true},"isFirstToSolveRun":false,"isAfterFirstOk":false}}}
```

After updates 4 and 5 the server sends this line and closes the response.

```jsonl
{"type":"sync-complete","throughSequence":5}
```

Kotlin consumers depend on `:api-client` and reuse one `AutoAnalystClient` per server. Call the suspending method from a coroutine and close the client on shutdown.

```kotlin
import org.icpclive.autoanalyst.client.AutoAnalystClient

suspend fun main() {
    AutoAnalystClient("http://127.0.0.1:8100").use { client ->
        println(client.contestStatus("practice"))
        val candidate = client.generations("practice").firstOrNull() ?: return
        client.eventFeed("practice", candidate.id).collect { frame -> println(frame) }
    }
}
```

Update the [wire models](api-model/src/main/kotlin/org/icpclive/autoanalyst/model), [contest routes](api/src/main/kotlin/org/icpclive/autoanalyst/api/ContestRoutes.kt), [generation routes](api/src/main/kotlin/org/icpclive/autoanalyst/api/GenerationRoutes.kt), [active routes](api/src/main/kotlin/org/icpclive/autoanalyst/api/ActiveRoutes.kt), [commentary routes](api/src/main/kotlin/org/icpclive/autoanalyst/api/CommentaryRoutes.kt), [worker routes](api/src/main/kotlin/org/icpclive/autoanalyst/api/WorkerRoutes.kt), [scoreboard routes](api/src/main/kotlin/org/icpclive/autoanalyst/api/ScoreboardRoutes.kt), client and [contract fixtures](api/src/test/resources/contracts/v1) together. The packaged API tests compare the JSON responses, generated examples and Kotlin decoding.

### Rebuild a contest

An ordinary restart compares normalized input and effective tuning with the newest staged or active generation. A match preserves worker progress. To bypass the comparison and reconstruct even if the stored input log is damaged, start the API once with the following command. Use an ordinary restart to resume interrupted work.

```sh
api/build/install/api/bin/api serve --config /path/to/contest --rebuild-contest
```

Watch `/status` for `activeGenerationId`, `stagedGeneration` and source synchronization. After source validation, analysts can use the previous active views and write notes while workers process the staged generation. Readiness stays at HTTP 503 until cutover. The new scoreboard owner and required workers must cover the staged boundary. On success the old generation becomes `retired`. Worker input and writes for superseded generations return HTTP 410. Notes and feed cursors survive.

If `historyRestricted` is true, earlier history contains a verdict covered by the current freeze. The API withholds the old views, commentary and both public-facing streams. Safe contest and scoreboard reads resume at cutover. The affected history stays unavailable until thaw or a corrected visibility policy. Never reset the contest database.

## Collect submission sources

Collection is optional and defaults to off. Before enabling it, restrict the internal `/api/v1/contests/{contestId}/submissions/{id}/files` routes and all their subpaths to trusted workers and operators at the deployment boundary. The API has no per-user access checks. Keep these routes out of browser-facing proxies. The external commentary listener never serves archives.

In [api.yaml](examples/config/api.yaml) set the following alongside `ingestion`.

```yaml
sources:
  enabled: true
  concurrency: 4
  retries: 3
  allowedOrigins: []
```

The API queues ZIP references advertised in live-v3 `RunInfo.sourceFiles`, including pending submissions. It takes up to four downloads at once by default. The concurrency setting accepts 1–64 and the retry count accepts 0–100. HTTP downloads use the CLICS feed's origin and credentials. For a separate archive host or another plugin, list any additional trusted origins in `allowedOrigins`, for example `["https://archives.example.org"]`. Those hosts receive no feed credentials. Redirects are refused. Local CLICS replay accepts local archives under the feed directory.

Each ZIP is limited to 16 MiB compressed, 64 MiB expanded and 1,024 entries. PostgreSQL stores the original bytes once per contest and archive SHA-256, plus ordered file names, sizes and content hashes. Successfully stored sources are **immutable for the contest**. Restart, forced rebuild and a changed URL all reuse the stored bytes. A replacement upstream under the same submission ID will go undetected.

### Inspect and retry a download

Substitute your contest and URL-encoded submission IDs. The bundled reference contest has no archives. The following example uses submission `101` from a source-enabled contest.

```sh
base=http://127.0.0.1:8100/api/v1/contests/practice
curl --fail-with-body "$base/submissions/101/files"
```

The response returns immediately with a status. A worker may append `?generationId=2` to either GET to select its current generation before activation. An obsolete worker generation returns HTTP 410. Without this parameter, reads use the active generation.

| Status | Action |
|---|---|
| `AVAILABLE` | Read the ordered archive manifests. Use `GET /submissions/101/files/0` for the original first ZIP. Indices start at zero. |
| `DOWNLOADING` | Defer analysis and check again later. Queued and in-progress work share this status. |
| `FAILED` | Find `source_failed` in the API logs by contest and submission ID. Inspect the HTTP status or error class and correct the cause before retrying. |
| `UNAVAILABLE` | Check that collection is enabled and the adapter advertises a source ZIP. Without a reference there is nothing to request. |

After fixing the issue, run the following on the internal network.

```sh
curl --fail-with-body -X POST "$base/submissions/101/files/retry"
curl --fail-with-body "$base/submissions/101/files"
```

The POST starts a fresh bounded cycle for an exhausted download with a known reference. It resumes at the first missing archive. Repeating it while work is pending or complete leaves that work alone. The default is one attempt and three retries per archive. Failures survive restarts. The API rediscovers links from live-v3 and keeps them out of PostgreSQL. Check for `source_available` or `source_failed` before assuming recovery.

## Run Katalyzer

Start the API as above. In a second terminal, use a directory containing just [common.yaml](examples/config/common.yaml) and [workers/main.yaml](examples/config/workers/main.yaml). Set `apiUrl` to the internal listener. The worker ID selects the file. The API can list `main` in `requiredWorkers` without having access to any worker files.

```sh
./gradlew :katalyzer:installDist
worker=katalyzer/build/install/katalyzer/bin/katalyzer
"$worker" validate-config --config /path/to/contest --worker main
"$worker" serve --config /path/to/contest --worker main
```

Check `curl http://127.0.0.1:8100/api/v1/contests/practice/workers`. With the reference contest, `main` should own the scoreboard and reach `receivedThrough: 5`. The worker logs `replay_complete` with three submissions. The scoreboard owner then logs `scoreboard_accepted` and separately confirms completed work. On a fresh database look for `checkpoint_accepted`, `progress.committedThrough: 5`, `progress.lag: 0` and an empty `progress.incomplete` list. A restarted worker still replays from zero and skips already committed ranges.

Read the [generation scoreboard](api/src/test/resources/contracts/v1/scoreboard.json) on the internal listener, substituting the generation ID from `/workers`.

```sh
curl http://127.0.0.1:8100/api/v1/contests/practice/generations/1/scoreboard
```

The endpoint returns HTTP 404 until the first complete snapshot arrives. South (team `2`) leads with `penaltyMs: 420000`. North (team `1`) has `1920000` after one wrong attempt. The worker sends complete gzip-compressed snapshots. It refreshes on new data and on each contest minute, coalescing bursts with `scoreboardMinInterval` (default `2s` of wall time).

### Configure automatic commentary

The [example worker](examples/config/workers/main.yaml) runs seven rules alongside the scoreboard. Phase announcements work across scoring modes. The other six rules use ICPC scoring. Each rule has an explicit `type`, `version: v1` and optional `settings`. The worker validates the configuration offline. Unknown rules, versions and settings fail validation.

| Rule | When it runs | Settings |
|---|---|---|
| `ContestStatusTransitions` | Contest starts, enters a frozen running phase or finishes | None |
| `AllProblemsSolved` | Every visible problem has a solve | None |
| `AllTeamsSolvedOneProblem` | Every visible team has a solve | None |
| `RejectedSubmissions` | A visible submission receives a rejected verdict before the team's first solve | `normalRankThreshold` defaults to 10 |
| `ProblemFirstSolved` | A submission is judged or its first-solve status changes | None |
| `RankingChange` | A verdict changes whether the team has solved the problem | `breakingPrioRanks` defaults to 5 and `normalPrioRanks` to 10 |
| `RankPredictor` | A new submission arrives pending | `rankThreshold` defaults to 10. `freezeRankThreshold` defaults to the same value and is 25 in the example |

Rank thresholds are inclusive and nonnegative. The breaking threshold must be at most the normal threshold. At or after the freeze, the predictor can report a submission without projecting its outcome. A feed that only delivers final verdicts yields no predictions.

Rejection messages cover earlier attempts by the same team across all problems, ordered by submission time. Pending attempts appear as `(pending)` and non-penalty verdicts in parentheses. A prior accepted attempt suppresses the message.

With the reference file, expect eight messages. These cover contest start and finish, one [first solve](api/src/test/resources/contracts/v1/first-solve.json) for South on Bridges, two ranking changes, both solve milestones and North's wrong answer. A worker confirms their receipt before advancing its checkpoint. Only the final candidates for completed subjects appear at activation.

For scoreboard-only operation set `rules: []`. To split work, move a rule from `workers/main.yaml` to `workers/extra.yaml` with `scoreboard: false`. Start both with their respective `--worker` IDs. Each process replays the entire generation. Only one current session can own each rule.

### Run the optional source worker

Enable [source collection](#collect-submission-sources) in `api.yaml` and copy [workers/sources.yaml](examples/config/workers/sources.yaml) alongside `workers/main.yaml`. Leave `sources` out of `requiredWorkers` so a missing ZIP cannot delay activation. Keep `SmallFixAfterAccepted` alone in this worker with `scoreboard: false`. Start it in a separate terminal.

```sh
worker=katalyzer/build/install/katalyzer/bin/katalyzer
"$worker" validate-config --config /path/to/contest --worker sources
"$worker" serve --config /path/to/contest --worker sources
```

For each visible ICPC acceptance, the worker compares the source with the team's latest strictly earlier incorrect attempt on the same problem. At most two line edits produce a `small-fix` message. A larger change completes the evaluation silently. A rebuild can reuse either result after checking the pair, verdicts, file manifests and rule settings. Look for `source_result_reused` in the worker log.

Missing files leave a gap in `progress.incomplete` on `GET /workers`. Newer fixes can still appear. The worker checks pending downloads about once a second and failed or unavailable sources about every 30 seconds. [Retry a failed download](#inspect-and-retry-a-download) after correcting the cause. The worker will pick it up without a restart. The bundled reference feed has no ZIPs, so leave this worker off for a standard replay.

### Recompute historical commentary

Run a finite job against the active contest after a rule fix or to review a settings change. The job reads the internal API, replays a fixed input prefix and exits. It takes no live worker role. The live workers can keep running.

Copy [small-fix.yaml](examples/config/recomputation/small-fix.yaml) to `recomputation/` in the contest configuration repository. The `configDirectory` field locates the directory containing `common.yaml` relative to the job file. It defaults to the job file's directory. Use the same explicit rule types, versions and settings as in the [worker configuration](#configure-automatic-commentary).

```sh
worker=katalyzer/build/install/katalyzer/bin/katalyzer
job=/path/to/contest/recomputation/small-fix.yaml
"$worker" validate-config --config "$job"
"$worker" recompute --config "$job"
```

The example previews `SmallFixAfterAccepted` for team `1` on `bridges` from minute 10 inclusive to minute 15 exclusive. The job still reads the wrong attempt at minute 3. Use quoted `H:MM:SS` times and team and problem IDs. Omit filters to cover the full prefix. Time filters use submission time. The two solve milestones and contest status transitions require an unfiltered job. A job can combine source and standings rules.

**Start with a dry run.** The default `dryRun: true` leaves commentary and both feeds untouched. The [JSON report](api/src/test/resources/contracts/v1/recompute-report.json) shows the generation and sequence, proposed commentary alongside any previous content, conflicts and deferred subjects. The reference contest has no ZIPs, so the example reports a deferred comparison unless you supply a source-enabled replay.

To apply, use a **new job ID** with `dryRun: false` and rerun the command. This starts a fresh job against the then-current input. Review the resulting report because live input may have changed since the preview. Successful, nonconflicting subjects are applied together. A confirmed empty result can retract an old message. Unavailable files or an absent evaluation leave it alone. Keep the corrected rule deployed for future generations.

| Exit | Operator action |
|---|---|
| `0` | Validation succeeded or the job finished without outstanding subjects. |
| `1` | Inspect the failure. After an interruption or a lost response, repeat the same command with the same job ID and settings. It resumes private staging or returns the saved report. A replaced generation requires a fresh job ID. |
| `2` | Fix the command or YAML. Validation is offline. The API checks team and problem IDs at registration. |
| `3` | The report lists conflicts or deferred subjects. Other changes in an apply job have committed. Check live results and ownership, or [retry failed downloads](#inspect-and-retry-a-download), then review outstanding work in a new job. |

See the [recomputation protocol](docs/autoanalyst-api-design.md#historical-recomputation) for conflict handling and recovery.

### Check first activation

The API waits for the current scoreboard owner to deliver standings at the initial boundary and for every `requiredWorkers` entry to complete all inputs through that point. The example requires `main`. Even with an empty list, a scoreboard is required. A session whose last heartbeat is older than `synchronization.workerHeartbeatTimeout` (default `10s`) cannot satisfy the gate. It retains ownership until released or explicitly replaced. Optional workers can join later.

At `generation_active` the API exposes the buffered updates in order. Workers resume from the boundary. A worker outage after activation can cause lag but leaves the last complete scoreboard available. Compare its `throughSequence` with `state.generation.throughSequence`.

```sh
base=http://127.0.0.1:8100/api/v1/contests/practice
curl -i http://127.0.0.1:8100/health/ready
curl "$base/state"
curl "$base/teams"
curl "$base/problems"
curl "$base/submissions"
curl "$base/submissions/102/history"
curl "$base/scoreboard"
```

These internal routes return HTTP 503 until the contest is active. Submission history contains visible revisions in generation sequence order. A hidden or unknown submission returns an empty list.

### Check worker progress

`GET /api/v1/contests/practice/workers` shows the latest heartbeat and observed position for each session. During replay and live operation, `progress` reports the generation, input head, contiguous committed position, lag and unfinished ranges. Compare `receivedThrough` and `committedThrough` within the same generation. If reception is current and the checkpoint trails, inspect the first gap and the worker logs. For example, [this worker](api/src/test/resources/contracts/v1/worker-progress.json) has finished 3–5 but still needs 1–2. The checkpoint stays at zero until the worker closes that gap.

The [result and checkpoint protocol](docs/autoanalyst-api-design.md#durable-completion-in-m23) describes independent writes, retries and how to confirm inputs that need no output.

Stop a worker with SIGTERM to release its assignments. After a crash or failed release, check `/workers` for the session ID and verify which worker you intend to retire. Append `--replace-session <sessionId>` to the new `serve` command to replace that entire assignment atomically. A conflict exits with code 1. The API retains ownership across restarts and never transfers it on a heartbeat timeout.

## Code Analyzer

Build with `./gradlew :code-analyzer:installDist`. Use native Git and a dedicated, private, initially empty directory for each contest's bare repository. Put [analyzer.yaml](examples/config/code-analyzer/analyzer.yaml) under `code-analyzer/` alongside the shared config. Relative analyzer paths resolve from that YAML file. Supply either a local root containing `team2/`, `team3/` and similar directories, or the CDS API base with a teams resource containing ZIP backup links. Credentials stay in a separate password file. Downloads use the configured origin only. Keep the server's local time zone consistent with ZIP timestamps.

`code-analyzer/build/install/code-analyzer/bin/code-analyzer serve --config examples/config` runs independent capture and analysis loops. Use `validate-config` for an offline settings check, `capture` for a single collection, `drain` for pending commits, `scan` to resubmit the entire history and `simulate` to replay at the configured rate. Scan and simulation leave the live acknowledgement untouched. All three delivery modes use the same immutable commit IDs. Point simulation at a disposable contest API.

The collector retains configured source extensions and timestamp evidence from adjacent Emacs and Vim autosaves. It skips symlinks and Git metadata. Multiple backups go under `backup_1/`, `backup_2/` and so on. A failed team retains its last snapshot. Each archive download and the total expanded files per team are limited to 64 MiB. A capture tag, `manifest.json` and Git blobs preserve the input. The API receives file statistics and references only. `refs/analyzer/ack` advances after acceptance. If delivery fails, fix the reported issue and resume with the same repository.

## Record edits and read the timeline

Send [a batch](api/src/test/resources/contracts/v1/edit-batch.json) to `PUT /api/v1/contests/practice/edit-batches/{batchId}` on the internal listener. Reuse the source, batch ID and identical body on retry. A changed payload returns 409. Team and problem references use visible IDs. Paths are relative and unique per team in a batch. The optional `inferredProblemId` seeds attribution for clients without a separate inference step.

Read `GET /api/v1/contests/practice/timeline?teamId=2&problemId=bridges` for edits, submission transitions and latest commentary. Optional `fromMs` is inclusive and `untilMs` exclusive. Add `includeRetracted=true` for withdrawn messages. Use `GET /edits` for individual observations, passing `nextOffset` back as `offset` to continue. Refresh affected views after an `edits` or `file-mapping` event.

In iCAT, open **Activity** to filter by team, group, problem and time. Zoom with the slider or mouse wheel, then click a bar or submission marker to inspect an interval. The view keeps its zoom as edits or mappings change. Open a file to review its inferred and manual assignments.

The contest resources `GET /activity`, `GET /teams/{teamId}/activity` and `GET /problems/{problemId}/activity` accept `groupId`, `fromMs`, `untilMs` and `bucketMs` (default 60000, minimum 1000). Each nonempty bucket counts distinct editing teams, edits and lines separately. A submission contributes its current visible result once at submission time. Ignored edits remain in raw history and are excluded from activity totals.

The legacy `/edit_activity/{id}` estimate of minutes is retired. Consumers requiring that estimate must migrate separately.

### Revise file mappings

Use **Files** in iCAT to find unclassified or overridden files and inspect manual and inferred histories. Blank interval bounds cover the entire file history. UI inputs use contest seconds. The API and CLI use milliseconds, inclusive at the start and exclusive at the end. To repeat an operation after a lost response, keep the request ID and decision unchanged.

Run `code-analyzer map --config <directory> mapping.yaml` with a file like this one.

```yaml
requestId: practice-ignore-1
decision:
  teamId: "2"
  path: A.cpp
  action: IGNORE
  author: Ada
  fromMs: 300000
  untilMs: 360000
```

`PUT /file-mappings/{requestId}` takes the decision object. `ASSIGN` needs a visible `problemId`. `IGNORE` preserves the raw edit but removes it from problem totals. `CLEAR` reveals the latest applicable inference. Each operation takes a new request ID. `INFER` records the method, algorithm version, configuration hash and evidence. The analyzer uses official labels and keywords keyed by problem ID. Run `scan` after changing keyword or decoration settings to revise existing files. `GET /files` returns the effective decision at the latest edit or `atMs`, with optional `unclassified=true` and `overridden=true` filters.

## Follow the analysis feed

After first activation, open the internal NDJSON stream. Leave it running and [write a note](#read-and-write-commentary) in another terminal to see the live update.

```sh
curl -N http://127.0.0.1:8100/api/v1/contests/practice/analysis-feed
```

Each nonblank line contains one [analysis frame](docs/autoanalyst-api-design.md#analysis-feed-payloads). Replay starts at sequence 1. A single `sync-complete` line marks the end of replay, then the connection stays open for live events. Ignore blank keepalives. A scoreboard or worker invalidation means the client should refresh the corresponding resource.

In this example replay ends at analysis position 8. The scoreboard covers five worker inputs. A worker change arrives live at position 9.

```jsonl
{"type":"scoreboard","sequence":6,"generation":1,"revision":1,"throughSequence":5,"operation":"invalidate"}
{"type":"workers","sequence":7,"operation":"invalidate"}
{"type":"workers","sequence":8,"operation":"invalidate"}
{"type":"sync-complete","throughSequence":8}
{"type":"workers","sequence":9,"operation":"invalidate"}
```

To reconnect, pass the last sequence applied to your retained state. For example, after applying sequence 8, request `/analysis-feed?after=8`. The Kotlin client exposes the same stream as `client.analysisFeed("practice", after = 8)`. Collect a new flow after a disconnect. Start from zero if you lost the state. The analysis cursor is independent of the Katalyzer input sequence and the external commentary token.

The API returns HTTP 503 while synchronizing or waiting for activation, 404 for an unknown contest and 400 for an invalid, repeated, negative or future cursor.

## Read and write commentary

After activation, use the internal listener to inspect automatic commentary and create a note for the reference contest. The [example note](api/src/test/resources/contracts/v1/note-write.json) references South, problem A and submission 102. Times are contest-relative milliseconds.

```sh
base=http://127.0.0.1:8100/api/v1/contests/practice
curl "$base/commentary"
curl -H 'Content-Type: application/json' \
  --data-binary @api/src/test/resources/contracts/v1/note-write.json "$base/commentary"
```

The response includes `id`, `revision`, `recordedAt`, `enteredFeedAt` and [content](api/src/test/resources/contracts/v1/note-content.json). The API stores `Watch {team:2} on {problem:bridges}` as `message` and `Watch #t2 on #pA` as `analystMessage`. The author is supplied by the client. Keep the internal listener isolated.

Use a new `requestId` for each change. Retrying an identical request returns its original revision, even if someone has since edited the note. On HTTP 409, read the latest revision before making a new edit. For example, replace `9` with the ID returned above and use its current revision.

```sh
id=9
curl -X PUT -H 'Content-Type: application/json' \
  -d '{"requestId":"edit-1","author":"Ada","expectedRevision":1,"note":{"message":"#t2 solved #pA","contestTimeMs":435000,"submissionIds":["102"]}}' \
  "$base/commentary/$id"
curl "$base/commentary/$id/history"
```

Send an explicit `"note":null` with a fresh request ID and the expected revision to withdraw the note. A later full replacement restores it under the same ID. The collection hides withdrawals unless `includeRetracted=true`. Individual reads and history retain them. Human writes cannot edit an automatic item. After a rebuild, an automatic item with `unverified: true` lacks confirming evidence in the new generation. It remains visible until its rule supplies a correction or withdrawal. Confirmation clears the flag without a broadcast update.

The [commentary protocol](docs/autoanalyst-api-design.md#commentary-revisions-in-m32) describes how a visible change enters the durable external log.

## Receive broadcast commentary

Use the literal path segment `contest` even when the configured ID is `practice`. Start the feed in a separate terminal before creating the example note. The three paths return HTTP 503 until activation and during source synchronization.

```sh
broadcast=http://127.0.0.1:8099/api/contests/contest
curl -N "$broadcast/event-feed"
curl "$broadcast/commentary"
curl "$broadcast/commentary/9"
```

The [CLICS 2023-06 stream](docs/autoanalyst-api-design.md#external-feed-and-corrections) replays public revisions in order and stays open. Ignore blank lines. Each [event](api/src/test/resources/contracts/v1/external-note.json) has an opaque `token`. Replace commentary by string `id` using the complete `data` object. A withdrawal updates the original ID with correction text. Collection and item reads return current public objects, including corrections. Unknown IDs return HTTP 404.

Save the token after applying each change. To resume, set `token` to the last saved value and run the following command.

```sh
curl -N -G --data-urlencode "since_token=$token" "$broadcast/event-feed"
```

An unknown, empty or repeated `since_token` returns HTTP 400. If you lose the cursor, replay from the start and deduplicate known tokens. Replaying a revision must never trigger another announcement.

## Reference contest

The [local replay fixture](tests/e2e/contest.ndjson) contains 17 CLICS events from the [legacy end-to-end test](https://github.com/icpc-live/autoanalyst/blob/7753fa6bfd858347cfae1ab0eec5e70361635983/tests/e2e/test_contest.py). Both teams attempt Bridges, whose ID is `bridges` and label is A.

| Contest minute | Team | Submission | Result |
|---|---|---|---|
| 3 | North (Owls) | 101 | Wrong answer |
| 7 | South (Foxes) | 102 | Accepted, first solve |
| 12 | North (Owls) | 103 | Accepted |

South finishes first with 7 penalty minutes. North finishes second with 32, including 20 minutes for the wrong answer. The fixture contains only contest events. The first browser scenario adds a seeded edit and an analyst note. A second scenario uses temporary team files and a local Git repository to check capture during an API outage, retry after a lost acknowledgement, rescans, time-scoped overrides and live chart updates.

## License

[MIT](LICENSE.md)
