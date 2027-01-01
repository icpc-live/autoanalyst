# AutoAnalyst v3 design

**Status** — Agreed architecture for the redesign. This document describes target behavior. The [current application](https://github.com/icpc-live/autoanalyst/blob/7753fa6bfd858347cfae1ab0eec5e70361635983/katalyze/src/main/kotlin/katalyzeapp/KatalyzerV2.kt) still uses MySQL and runs ingestion, analysis, and HTTP serving together. Endpoint spellings, ports, serialized examples, and configuration keys below illustrate the contracts unless identified as existing interfaces.

AutoAnalyst ingests each contest once and owns its durable history. Katalyzer computes standings and commentary from a replayable contest stream. Code Analyzer observes editing activity and estimates which problems teams are working on. iCAT presents their combined results and lets analysts contribute notes and corrections.

The central recovery guarantee is that **rebuilding a contest can change our understanding of its history without announcing the same news twice**. A first solve missed during an outage must still reach the commentary feed if the evidence supports it. Suppress apparent first solves caused solely by staged replay order. [Transparent upstream reconnects](#live-consistency-checks) have weaker guarantees.

**Rewrite boundary.** AutoAnalyst v3 is a complete rewrite. The first commit on `autoanalyst-v3` removes the legacy code. Git revision `7753fa6` remains the behavioral reference. The [implementation plan](implementation-plan.md) tracks work and acceptance tests. [AGENTS.md](../AGENTS.md) describes how to work in this repository.

## Contents

- [System boundaries](#system-boundaries)
- [Modules and API contracts](#modules-and-api-contracts)
- [Configuration](#configuration)
- [Contest ingestion and visibility](#contest-ingestion-and-visibility)
- [Generations and recovery](#generations-and-recovery)
- [Worker protocol](#worker-protocol)
- [Analysis and commentary](#analysis-and-commentary)
- [Historical recomputation](#historical-recomputation)
- [Scoreboard](#scoreboard)
- [Code Analyzer and file mappings](#code-analyzer-and-file-mappings)
- [Activity and timeline](#activity-and-timeline)
- [Feed persistence and synchronization](#feed-persistence-and-synchronization)
- [iCAT workspaces](#icat-workspaces)
- [PostgreSQL and artifacts](#postgresql-and-artifacts)
- [Deployment and updates](#deployment-and-updates)
- [Monitoring and failure handling](#monitoring-and-failure-handling)
- [Deployment scale and optional goals](#deployment-scale-and-optional-goals)
- [Compatibility and design limits](#compatibility-and-design-limits)

## System boundaries

```mermaid
flowchart LR
    CDS["Contest systems / local replay"] -->|live-v3 adapters| API
    API["AutoAnalyst API · Kotlin / Ktor"] <--> PG[("PostgreSQL")]
    API -->|Generation event feed| K["Katalyzer workers"]
    K -->|Results and checkpoints| API
    Backups["Team backups"] --> CA["Code Analyzer"]
    CA <--> Git[("Git history")]
    CA <-->|Metadata, edits, mappings| API
    API -->|Resources and analysis feed| ICAT["iCAT"]
    ICAT -->|Analyst notes and overrides| API
    API -->|CLICS commentary| Broadcast["External consumers"]
```

Only the API holds database credentials during normal operation. Clients use contest resources and analytical operations over HTTP. There is no SQL passthrough. The [offline recovery runbook](generation-recovery.md) covers exceptional direct PostgreSQL access during downtime.

| Component | Owns |
|---|---|
| AutoAnalyst API | Upstream adapters, tuning, freeze filtering, persistence, generations, replay, worker coordination, effective mappings, aggregation, revisions and external publication |
| Katalyzer | Computed contest data, global standings, potential ranks, rule evaluation, dependency checks, automatic commentary and correction wording |
| Code Analyzer | Team backup collection, Git history, file observations, diffs, language detection and problem inference |
| iCAT and CLI clients | Presentation, analyst notes, manual assignments, ignores and corrections |

One Ktor service has two listeners backed by the same domain services. The proposed internal listener is `:8100` under `/api/v1/contests/{contestId}`. All short paths below are relative to this base unless explicitly marked external. The external listener on `:8099` preserves the existing read-only CLICS 2023-06 commentary contract. The literal `contest` segment identifies the contest selected for that listener.

| Feed | Consumer | Position | Payload |
|---|---|---|---|
| `/generations/{g}/event-feed` | Katalyzer, replay jobs | Sequence within contest and generation | Tuned contest updates and internal synchronization markers |
| `/analysis-feed` | iCAT, internal consumers | Sequence within contest, across generations | Visible resource changes, invalidations and lifecycle events |
| External `/api/contests/contest/event-feed` | Broadcast consumers, including live-v3 | Durable CLICS event token within contest | Commentary events only |

### Internal resource map

| Representative paths | Purpose |
|---|---|
| `/status` | Operational diagnostics for the configured contest, initially database availability |
| `/state`, `/teams`, `/problems`, `/submissions`, `/submissions/{id}/history` | Read effective contest data, current submission results and observed transitions |
| `/submissions/{id}/files`, `/submissions/{id}/files/{index}`, `/submissions/{id}/files/retry` | Read availability and ZIP manifests, retrieve an original archive or manually retry exhausted downloads |
| `/generations`, `/generations/{g}`, `/workers` | Discover active and staged generations, source synchronization, ownership, checkpoints and lag |
| `/generations/{g}/analysis`, `/generations/{g}/scoreboard`, `/generations/{g}/workers/{workerId}/checkpoint` | Write independently retryable results and progress within one generation |
| `/scoreboard`, `/commentary`, `/commentary/{id}/history` | Read visible results and revisions, submit or correct analyst notes |
| `/recomputation-jobs`, `/recomputation-jobs/{jobId}/results`, `/recomputation-jobs/{jobId}/finish` | Register or resume finite jobs, stage private outcomes and preview or apply them |
| `/edit-batches`, `/files`, `/edits`, `/activity`, `/timeline` | Submit observations, manage inference and overrides, query activity and history |

Internal resources must remain off the external commentary interface. Application-level authentication and role management are deferred. Deployments must isolate internal access and keep privileged source files and server configuration out of browser bootstrap data and public feeds.

### Representations and identifiers

Use `live-v3` as the common **computational model**. Native adapters produce contest information, run updates and optional upstream commentary. Workers convert the stream back into the types used by [RuleInterface](https://github.com/icpc-live/autoanalyst/blob/7753fa6bfd858347cfae1ab0eec5e70361635983/katalyze/src/main/kotlin/rules_kt/RuleInterface.kt). AutoAnalyst owns versioned representations for HTTP, event logs, snapshots and persisted analytical outcomes. Replaying retained data requires a reader or conversion for its recorded schema version. A library upgrade alone must never change the interpretation of a stored object.

Resource IDs are opaque strings scoped to a contest. Keep upstream IDs distinct from display labels. Problem `bridges` may have label `A`. The [existing commentary reference conversion](https://github.com/icpc-live/autoanalyst/blob/7753fa6bfd858347cfae1ab0eec5e70361635983/katalyze/src/main/kotlin/katalyzeapp/CommentaryEntityReferences.kt) illustrates the boundary between iCAT's `#t2` / `#pA` and CLICS `{team:2}` / `{problem:bridges}`. Use stable IDs internally and resolve labels using the applicable contest metadata.

The initial [worker model](../api-model/src/main/kotlin/org/icpclive/autoanalyst/model/v1/ContestUpdate.kt) encodes the sealed `ContestUpdate` type with [`contest.v1`](../live-v3-adapter/src/test/resources/contest.v1.json) and [`run.v1`](../live-v3-adapter/src/test/resources/run.v1.json) discriminators. Absolute instants use ISO 8601 UTC strings. Relative times and durations use whole milliseconds, including the freeze offset from contest start. Verdict identity includes the short name, penalty flag and acceptance flag. Two compilation errors can share the same short name and differ in penalty.

This projection carries scoring settings, contest phase, team, group, organization, language and problem metadata, and pending, ICPC or IOI results. Source files, media URLs and templates, arbitrary custom fields, people, account records and presentation settings stay outside it. A run can carry an opaque account ID. Keep private inputs separate when adding source retrieval and media views.

## Modules and API contracts

Use a single Gradle multi-project build. The three Kotlin/JVM applications run independently. Keep internal packages together until a real sharing need justifies another module.

| Module | Responsibility and dependencies |
|---|---|
| `api-model` | AutoAnalyst wire types and `kotlinx.serialization`. No Ktor, database or live-v3 dependencies. |
| `config` | Strict YAML loading, shared contest settings and console logging for the JVM processes |
| `api-client` | Handwritten typed Kotlin clients over Ktor Client with CIO, using `api-model` |
| `live-v3-adapter` | Shared conversions between `api-model` and live-v3 CDS core, with explicit units, optional fields and scoring semantics |
| `api` | Ktor listeners, ingestion plugins, native CLICS types, adapter, domain services and all persistence |
| `katalyzer` | API client, adapter, live-v3 computations, rules and finite recomputation CLI |
| `code-analyzer` | API client, local backup and Git processing, inference and CLI operations |
| `icat` | Standalone React and TypeScript project. Gradle orchestrates npm tasks for complete builds. |

Use live-v3 [`4db3b0c158`](https://github.com/icpc/live-v3/commit/4db3b0c158615927499b23172a3906bbbe507d16) through JitPack and freeze the revision for the contest. The legacy pin `7ecd7152ef` is a comparison point. Support an optional local Gradle composite build via `-PliveV3Path=…` with explicit substitutions where needed. Prefer adapting AutoAnalyst to public live-v3 APIs. Avoid an upstream change or fork unless a concrete correctness issue remains. Test plugin discovery in packaged distributions.

Use finite timeouts for ordinary requests and independent connection and streaming policies for NDJSON. Expose frames as Kotlin `Flow`. Share retry and backoff code. Retry safe reads and idempotent writes with the same identity. Consumers decide the resume position and whether to reconstruct state. Propagate malformed data, ownership conflicts and retired generations to the caller. A received frame alone never advances durable progress.

### Specification and clients

Generate OpenAPI 3.1 from Ktor routes and Kotlin serialization models. Supply explicit schemas, examples and errors where inference is incomplete, especially for discriminated events, optional fields and custom serializers. Describe NDJSON endpoints and register individual frame schemas. Handwritten protocol guides explain ordering, reconnects, activation, failures and corrections. Serve the specification and locally bundled Swagger UI on the internal listener only.

The internal listener serves the generated document at `/api/v1/openapi.json` and Swagger UI at `/swagger`. The [first contract](../README.md#internal-api) exposes `GET /api/v1/contests/{contestId}/status` before ingestion begins. For the configured ID, return HTTP 200 with the ID and a live database availability check. During an outage this lets operators read diagnostics while readiness returns 503. An unknown contest returns HTTP 404 and a JSON error with a stable code and message.

Generate and commit iCAT types with `openapi-typescript`. A Gradle task regenerates them and CI checks freshness. Keep browser HTTP and NDJSON handling handwritten. Verify serialized examples against both clients, including differences between omitted properties and explicit nulls. Define a lossless wire encoding for counters that could exceed JavaScript's safe integer range. Keep contract fixtures for durable events, snapshots and external CLICS messages. Automated OpenAPI compatibility comparisons can wait.

## Configuration

The [API startup instructions](../README.md#run-the-api) and [examples](../examples/config) show the currently implemented subset. Select the directory with `api serve --config <directory>` or check it offline with `api validate-config --config <directory>`.

Keep contest configuration in a separate Git repository. Use Hoplite with typed YAML, strict key checking, Kotlin defaults and explicitly selected files. Each application reads `common.yaml` for the contest ID, API URL and time zone plus its own file. Resolve references relative to the referring file. Avoid implicit environment, system property or user-file overrides and general inheritance. Load once at startup. Operational flags such as `--rebuild-contest` are explicit.

| File | Contents |
|---|---|
| `api.yaml` | Listeners, PostgreSQL, required workers, upstream file references and synchronization settings |
| `cds/settings.json` | Native live-v3 source and plugin settings |
| `cds/advanced.json` and optional additions | Ordered native tuning lists |
| `workers/<id>.yaml` | Stable worker ID, scoreboard responsibility and typed rules with explicit `type` names |
| `code-analyzer/analyzer.yaml` and referenced files | Backup source, repository, language extensions, keywords and team-specific decorations |
| `recomputation/*.yaml` | Standalone job scope and settings |
| `deployment/compose.yaml` | Contest deployment and enabled services |

For example, the API can reference an existing ICPC Live configuration and add contest-specific overrides.

```yaml
ingestion:
  settingsFile: cds/settings.json
  credentialsFile: /run/secrets/cds-credentials.json
  tuningFiles:
    - cds/advanced.json
    - cds/autoanalyst-overrides.json
synchronization:
  initialDataTimeout: 120s
  inactivityTimeout: 10s
  consistencyCheckInterval: 60s
requiredWorkers: [main]
```

Use native live-v3 `CDSSettings.fromFile` and `TuningRule.listFromInputStream`. Concatenate zero or more tuning files in the listed order. Resolve `$creds.*` through the mounted credential JSON. Keep secrets outside Git, mount only the files each process needs and exclude secret values from logs, browser data, hashes and stored configuration. A plugin that parses successfully still needs a supported synchronization policy.

Use explicit registries for rule factories, source capabilities and backup methods. Decouple configuration names from Kotlin class names. Each executable offers `validate-config` using its startup decoder. Report file and field paths, duplicate keys, unknown settings, invalid durations, missing references and conflicting assignments. Check worker coverage and ownership across files when available, then enforce ownership at registration. Check metadata-dependent settings when contest data is available. Distinguish unsupported optional features from invalid settings.

Record the deployed configuration commit separately from deterministic hashes of effective tuning, per-rule settings, inference and operational settings. Include defaults and referenced content, normalize equivalent values, preserve meaningful ordering and ignore formatting and comments. A change to an unrelated file must not invalidate analytical work. Restart the affected component to apply file changes. Manual mappings and iCAT preferences take effect independently.

## Contest ingestion and visibility

A contest can run entirely through a native `live-v3` CDS plugin. The common model must work without CLICS endpoints, original judgement objects, source files or upstream resume tokens. Adapters declare the data and synchronization mechanisms they support. A worker can skip a rule whose prerequisites are unavailable. Missing inputs for an individual observation must remain distinguishable from a completed negative analysis.

| Input | Evidence that the initial load is ready |
|---|---|
| CLICS HTTP | Unmodified live-v3 flow compatible with a fixed REST target as described below |
| Full-reload plugin such as PCMS or Codeforces | First successful complete `loadOnce()` result processed, preserving the load boundary before flattening updates |
| Finite local NDJSON | End of input for ordinary non-emulated replay |
| Other incremental plugin | An explicit adapter-specific completion policy |

Compare subsequent full loads with existing state and emit changes within the same generation. Retry failed polls. Reject unsupported configurations explicitly, including incremental adapters without a completion policy.

The [full-reload implementation](../README.md#poll-a-full-reload-source) calls the plugin directly and validates each complete snapshot before applying changes. It orders runs by contest time, preserves opaque IDs and represents removal with a hidden replacement. An unchanged poll consumes no log position. The last good state remains readable on a failed poll. The first successful poll establishes the initial boundary even if the contest has no submissions.

The durable input is the sequence of visibility-safe normalized updates observed through live-v3. Each submission carries its effective pending or judged result. Preserve observed changes such as AC followed by WA. Do not store individual CLICS judgement objects or expose a separate judgement collection. A transition coalesced before delivery may be unknowable. A worker cannot treat missing historical context as a negative evaluation.

For [finite replay](../README.md#replay-a-staged-generation), read one unchanging local CLICS file. Check the events with the pinned version-specific decoder first because the native loader can skip malformed input. Ignore the loader's initial placeholder metadata. Give the local flow 120 seconds to finish so a retry loop cannot block startup indefinitely. A successful collection supplies a complete candidate in memory before any event is written. These limits and the finite end-of-input rule apply only to local replay.

Serialize imports on the contest row. Allocate contiguous positions from one in observed order, suppressing unchanged replacements of each resource. Commit the [generation, boundary and log](../api/src/main/resources/schema.sql) together. The `generation_state` view selects the latest metadata and latest replacement per submission. The same indexed log preserves observed history. Comparing the ordered payloads excludes local recording timestamps, so identical replay preserves a staged or active generation across restarts. A different replay aborts the previous candidate atomically with its replacement. Changed input or tuning stages a replacement alongside the active generation. The [startup flag](../README.md#rebuild-a-contest) bypasses matching, including for an interrupted candidate. An ordinary restart reuses an identical candidate and its durable buffer. The status response distinguishes the active ID from the staged generation and reports `historyRestricted` if replaying the immutable history would disclose a newly frozen verdict.

### Tuning and freeze

The API applies the ordered contest-wide tuning rules before distributing contest state. Preserve the original, visibility-safe contest metadata alongside the effective representation. Each generation records one immutable tuning configuration and its hash. **Every tuning change creates a new generation**, even for a display-only change. Compare configuration on startup. Analytical rule settings, analyzer heuristics and manual mappings have their own lifecycles.

Upstream visibility is the first line of protection. The API also enforces the effective freeze at ingestion, using **submission contest time**. A submission made before the boundary can receive a public verdict during the freeze. A submission at or after the boundary stays pending while frozen. Discard hidden verdicts, including those embedded in run updates, before persistence, logging, analysis or distribution. Do not expose a verdict until its submission time and visibility are known. Reconcile on thaw because an upstream system may never resend a discarded verdict.

Apply the same visibility policy to synchronization targets. Compare upstream objects before presentation or scoring overrides so a tuned name or penalty cannot prevent synchronization. A previous generation must never expose data newly hidden by a stricter visibility policy. Withhold affected reads if a safe fallback is unavailable.

## Generations and recovery

A **generation** is one reconstruction of a contest under a fixed tuning configuration. At most one generation is active for a contest. Consumers use the active generation by default. Workers explicitly select the generation whose input and analysis they are processing. Candidate standings and analytical writes stay private until activation.

| Situation | Behavior |
|---|---|
| Ordinary API restart | Restore committed state and durable AutoAnalyst positions. Reconnect through live-v3, synchronize privately and reconcile against the active generation before exposing changes. An unchanged restart need not create a generation. |
| Transparent upstream restart during live operation | Let live-v3 reconnect. Suppress unchanged effective updates, report persistent discrepancies and leave any forced rebuild to the operator. |
| Forced startup rebuild, e.g. `--rebuild-contest` | Reconstruct from the configured source even when stored contest state is wrong. Previous counts and IDs are diagnostic only. |
| Worker restart | Restore that worker from the existing generation log. |
| Rule fix or inference change | Recompute the affected analysis independently of contest ingestion. |

During a rebuild, readers continue to see the last known good state where possible. Standings may be stale. Expose synchronization status. Analysts can still write notes and Code Analyzer can submit observations. These records, manual overrides and external commentary history belong to the contest and survive generation changes. At first startup there is no fallback state.

### CLICS replay compatibility

The [CLICS 2023-06 event feed](https://ccs-specs.icpc.io/2023-06/contest_api#event-feed) permits duplicate, reordered and coalesced updates. There is no general marker for the end of an ongoing contest's replay prefix. The [reviewed live-v3 loader](https://github.com/icpc/live-v3/blob/4db3b0c158615927499b23172a3906bbbe507d16/src/cds/plugins/clics/src/main/kotlin/org/icpclive/cds/plugins/clics/ClicsDataSource.kt#L72-L106) normally waits for a one-second gap before emitting accumulated state. Its public flow has no preload completion frame. A pause may release partial state and sustained traffic may delay the first update.

1. Start consuming the native flow privately. In parallel, fetch one fixed REST target covering contest state, teams, problems, submissions and effective results. Project judgements into the same visible result per submission as [live-v3](https://github.com/icpc/live-v3/blob/4db3b0c158615927499b23172a3906bbbe507d16/src/cds/plugins/clics/src/main/kotlin/org/icpclive/cds/plugins/clics/ClicsModel.kt#L163-L192). Include updates processed while the requests were in flight.
2. Compare IDs and normalized values before presentation and scoring overrides. A demonstrably later state can satisfy a target, for example the same pending submission completing. A later judging timestamp alone does not establish a newer revision. Additional objects are allowed.
3. Require compatibility **simultaneously** across the target, with mandatory references resolved. Reopen a discrepancy if a later update invalidates an earlier match. Counts, silence and a missing object in partial replay cannot establish completeness or deletion. Once compatible, establish the worker boundary below. Never wait for a second quiet period.

Two configurable failure timers apply to CLICS startup and rebuilds.

| Timer | Default | Failure condition |
|---|---|---|
| Initial data | `120s` | No first live-v3 contest update since starting the flow. Raw preload progress is invisible. |
| Synchronization inactivity | `10s` | After both the first update and fixed target are available, state is still incompatible and there has been no state-changing update for the interval. Ignore duplicates and keepalives. |

On either timeout, record a safe diagnostic with the phase, elapsed time and available discrepancies, keep the candidate inactive and **terminate the API with an error for immediate investigation**. Do not automatically restart, retarget or activate. Neither timer applies to ordinary live operation or full-reload polls.

The [HTTP implementation](../README.md#follow-a-clics-server) also fails startup if the fixed target cannot be fetched. It ignores the native loader's initial placeholder metadata. Each worker replay reads through the visible head captured at request time. New batches advance that head transactionally under a generation, tuning and expected-position check.

Compatibility is an operating assumption. Separate REST responses may describe different instants. A replay may never contain an observed intermediate state, or may briefly match and then diverge. Unrelated changes can postpone the inactivity timeout indefinitely. Expose outstanding discrepancies and elapsed time.

### Live consistency checks

During live CLICS operation, periodically reuse the REST comparison with a fresh target (suggested interval `60s`). Compare both directions for persistent extra or missing objects as well as differing effective results. Allow concurrent additions and time for the stream to catch up. Distinguish failed REST requests from actual differences. Report persistent differences through structured logs, the status API and iCAT. **An operator decides whether to rebuild.** Never infer deletions, terminate the API, retarget an in-progress startup or start a replacement generation just from a periodic check.

The [HTTP retry loop](https://github.com/icpc/live-v3/blob/4db3b0c158615927499b23172a3906bbbe507d16/src/cds/plugins/clics/src/main/kotlin/org/icpclive/cds/plugins/clics/ClicsDataSource.kt#L159-L180) can reconnect without notifying AutoAnalyst. The model and seen tokens can survive. Reused tokens may hide changes and omitted objects may linger. Historical intermediate states may reach live rules before a periodic check detects anything. A transient wrong announcement is possible even if the next comparison succeeds. Preserve publication history and correct affected claims through reconciliation. The public flow offers no durable upstream cursor or reliable reconnect boundary.

### Activation boundary

```mermaid
sequenceDiagram
    participant S as Source
    participant A as AutoAnalyst
    participant W as Required workers
    participant I as iCAT
    A-->>I: Serve generation 17
    S->>A: Replay into generation 18
    A->>W: Staged updates for generation 18
    A->>W: sync-complete through sequence 8542
    S->>A: New changes buffered beyond 8542
    W->>A: Results, scoreboard and checkpoints through 8542
    A->>A: Reconcile and atomically activate 18
    A-->>I: generation-activated
    A->>W: Continue from 8543
```

After source synchronization, incorporate concurrent updates through a defined sequence `B`. Durably buffer later input without advancing the candidate state exposed at `B`. Workers can process staged input before cutover. The API exposes the boundary both in generation metadata and in the ordered stream for reconnecting workers.

**First activation in M2.4.** The first complete import seals `boundarySequence`. Subsequent input advances `ingested_sequence` in the same ordered PostgreSQL log. While staged, `throughSequence` stays at the boundary and `bufferedCount` reports the difference. The current-state view, worker stream and authorized write ranges all stop at that visible head. A finite `sync-complete` frame carries the request head and the original `boundarySequence`, which defaults to the head when absent.

The API locks the contest, current worker sessions and generation in that order. It checks the current scoreboard owner's snapshot at the boundary and compatible contiguous coverage for each required worker. A missing or stale session blocks its required role. The default `synchronization.workerHeartbeatTimeout` is 10 seconds and affects only this check. No role expires automatically. After activation, lagging workers catch up from the same log.

One transaction switches the generation to `active` and exposes the full ingested head. This drains the buffer without copying events. An append racing that commit takes the same generation lock and retains its sequence. Internal `/state` includes the generation and effective metadata. The team, problem, submission and submission history routes select visible data from that generation. `/scoreboard` serves its last accepted snapshot, which can trail the new input head. These reads return HTTP 503 before first activation. See the [operator checks](../README.md#check-first-activation).

Activation requires accepted results and contiguous checkpoints through `B` from all required workers, an authoritative scoreboard at `B` and reconciliation of the covered rule scopes. Optional workers may lag. Preserve unverified results outside completed scopes. If synchronization evidence becomes unreliable, revalidate or abandon the candidate. A failed required worker blocks activation.

Commit the new active generation, corresponding visible state and feed changes atomically. Reconcile against the latest contest-wide notes and history, including writes during rebuilding. Workers target only the newest staged or active generation. Fence the old generation's workers from the start of staging. Active readers and note writers take a shared contest lock before selecting the active row, so they observe either side of cutover. Retire the old generation and drain buffered updates in order. A failure before commit leaves the old generation active. A restart after commit recovers the new one. Never announce every intermediate candidate change.

## Worker protocol

AutoAnalyst configures a static set of required worker IDs, for example `main`. Each Katalyzer process dynamically registers its stable worker ID, scoreboard responsibility, rule IDs, algorithm versions and effective configuration hashes. Status exposes the current session, owned rules, generation, latest heartbeat, committed checkpoint and lag. A worker's liveness alone is insufficient evidence of completed analysis.

**Exclusive ownership** applies to each `(contestId, ruleId)`, including the authoritative scoreboard role. Overlapping live registrations conflict. A new version does not create a new ownership namespace. A process receives a session ID. On explicit transfer or replacement the API invalidates the previous session. Every result and checkpoint write verifies ownership, session, generation and input freshness. A disconnected process cannot revive its authority by sending a late write. Session checks coordinate writers and do not authenticate callers.

### Registration and liveness in M2.1

The [worker command](../README.md#run-katalyzer) takes the ID from `--worker <id>` and reads `workers/<id>.yaml`. Worker IDs, rule types and versions begin with an ASCII letter or digit and may contain letters, digits, underscores, dots and hyphens up to 128 characters. Each rule supplies an explicit `type`, `version` and optional `settings`. The registry validates each setting and applies typed defaults before hashing the UTF-8 JSON encoding of the key-sorted map of normalized string values with SHA-256. Only the hash travels with the rule ID and version. See [worker configuration](../README.md#configure-automatic-commentary).

| Internal request | Behavior |
|---|---|
| `GET /workers` | Return [configured required IDs and current sessions](../api/src/test/resources/contracts/v1/workers.json), including the latest heartbeat and observed position. |
| `POST /workers` | Acquire all roles in one transaction. Retry the [same registration](../api/src/test/resources/contracts/v1/worker-registration.json) with the same per-launch `registrationId` to recover a lost reply. |
| `POST /workers/{workerId}/heartbeat` | Supply `sessionId` and optionally `generationId` and `receivedThrough`. A heartbeat without a generation updates liveness only. A stale generation returns HTTP 410. |
| `POST /workers/{workerId}/release` | Retire the supplied `sessionId`. Repeated releases of that session leave any successor untouched. |

Running workers send a heartbeat about once a second. PostgreSQL preserves ownership across API restarts. A missed heartbeat alone never releases a role. Registration can become visible to other clients before the worker receives its session ID. On graceful shutdown the worker lets the current registration request finish within its HTTP timeout so it can release the returned session. Shutdown cancels retry delays. A lost reply or forced termination can still leave a session open.

To supersede a disconnected process or transfer its roles, include its exact `replaceSessionId` in the new registration. The API retires that entire session only if the new assignment succeeds. A competing owner, mismatched replacement, changed registration retry or heartbeat on a retired session returns HTTP 409. The worker exits on a conflict. Retired registration IDs stay retired.

`receivedThrough` records the highest sequence applied to the in-memory replay for this session and generation. The API checks it against the generation head and ignores older positions. It grants no checkpoint or activation credit. During a transient interruption the same process retries from its in-memory cursor. A new process or generation always starts at zero.

### Input and replay

The API broadcasts the same contest log to independent consumers. Each generation has its own NDJSON stream and a fresh Katalyzer pipeline. A connection never switches to another generation. Illustrative frames for `GET /generations/18/event-feed?after=8540` follow. Update payloads are abbreviated.

```jsonl
{"type":"update","sequence":8541,"data":{"type":"run.v1","id":"102","result":{"type":"pending"}}}
{"type":"update","sequence":8542,"data":{"type":"run.v1","id":"102","result":{"type":"icpc","verdict":{"shortName":"AC"}}}}
{"type":"sync-complete","throughSequence":8542}
```

The marker means the producer has reached the specified boundary. It does not mean the worker has processed or committed it. A consumer can discover an aborted generation and stop the corresponding pipeline. Live processing applies computed data and standings calculations after decoding the already tuned updates.

In M1.2, [generation discovery](../api/src/test/resources/contracts/v1/generation.json) and the [worker stream](../api/src/test/resources/contracts/v1/worker-run.json) use integer IDs and sequence numbers capped at `2^53 − 1` in PostgreSQL for exact JSON decoding. The marker consumes no sequence. A finite feed ends immediately after the marker. Reconnecting at the boundary repeats it. Workers must treat gaps and premature EOF as failures. The API returns HTTP 410 for a replaced candidate. Discovery and replay remain private to the internal listener.

On restart, **replay from the beginning** to restore in-memory state. For unchanged rules suppress already committed writes through the checkpoint. Reuse compatible expensive outcomes where possible. Then process the remaining events normally. A checkpoint alone cannot initialize a stateful rule. The protocol allows a versioned contest snapshot with its exact generation and sequence followed by incremental events. Such a snapshot is sufficient only when the consumer can reconstruct all required state from it.

### Output and progress

Results are independent idempotent writes. An explicit checkpoint records the highest **contiguous** sequence durably handled by a worker in a generation. A worker can prioritize or parallelize suitable analyses, even if it must consume input in order to build context.

| Operation | Contract |
|---|---|
| Write outcomes, commentary candidates or a scoreboard | Retry safely under stable identities. Reject stale inputs, revisions or sessions. |
| Advance checkpoint | Advance monotonically after every required result through the position is durable. An event can require no output. |
| Retry after a crash | Reconstruct state and repeat or reuse unfinished work. A lost acknowledgement cannot duplicate a message or advance a checkpoint prematurely. |

For example, if sequences 103 and 104 finish before 100–102, their results may be stored immediately. The checkpoint stays at 99 until the gap closes. Live writes from a single event can become visible at different times. Staged writes remain private. Workers never need a shared task queue to receive the same input.

### Durable completion in M2.3

The following internal operations verify the current session and its responsibilities under a database lock and check the worker target generation in the same transaction.

| Request | Meaning |
|---|---|
| `POST /generations/{g}/analysis` | Store [one successful evaluation](../api/src/test/resources/contracts/v1/analysis-write.json). The receipt identifies its sequence and subject. Staged candidates stay private. A later live result updates its subject in the same transaction. |
| `POST /generations/{g}/workers/{workerId}/analysis-history` | Send `sessionId` and the exact `rule` assignment. Recover [receipts](../api/src/test/resources/contracts/v1/analysis-history.json) for this generation and keyed results from this contest with the same rule ID, version and configuration hash. Empty candidate lists are reusable too. Exclude aborted generations, including results left behind during interrupted cleanup. |
| `PUT /generations/{g}/workers/{workerId}/checkpoint` | Confirm [an inclusive range](../api/src/test/resources/contracts/v1/checkpoint-write.json) of completed inputs. The response is the [current progress](../api/src/test/resources/contracts/v1/worker-progress.json), including all remaining gaps. |

An evaluation is unique within a contest and generation by input sequence, rule ID, algorithm version, configuration hash and subject. Store the original session as provenance. Dependencies currently reference input sequences through that evaluation. Identical retries succeed even after an authorized transfer. A conflicting payload for the same evaluation or an extra subject after completion returns HTTP 409. Later input positions can record new evaluations of the same subject.

For each range the worker lists every assigned rule exactly once and names the complete set of evaluated `(sequence, subject)` pairs for that rule. The API verifies exact agreement with stored results. An empty list explicitly declares that the rule had no subjects in this range. A subject evaluated with zero candidates still needs a result. A failed or deferred evaluation leaves its input incomplete. Katalyzer determines applicability and the required subjects. The API also requires a scoreboard from the submitting session covering the range if it owns that role. Missing work returns HTTP 409 and leaves progress unchanged.

PostgreSQL merges successfully verified ranges with `int8multirange`. The first missing sequence minus one is `committedThrough`, or the generation head if all inputs are complete. `lag` is the head minus that checkpoint, so it includes work completed beyond a gap. `incomplete` lists only the actual gaps. `GET /workers` includes this information in each current session’s `progress` when a staged or active generation is available. Heartbeats track reception independently.

The worker ID, scoreboard responsibility and sorted rule assignments define checkpoint compatibility within a generation. Reordering rules preserves progress. Changing an assignment starts separate coverage. A new session rebuilds in-memory state from zero, reuses matching results and explicitly acknowledges unfinished ranges. After replay, the worker submits a checkpoint listing the receipts for every assigned rule in the completed range. A scoreboard owner waits for the corresponding snapshot to be accepted. A coalesced snapshot covers all intermediate rule receipts through its input position. A lost response retries the same outcome or checkpoint.

## Analysis and commentary

### Initial rules in M3.1

The [rule engine](../katalyzer/src/main/kotlin/org/icpclive/autoanalyst/katalyzer/Rules.kt) evaluates each input after live-v3 has applied all derived changes. A single rejudgement can change first-solve status on another submission. Katalyzer compares the states immediately before and after that input, so intermediate derived events cannot generate extra candidates. The adapter keeps native rankings and optimistic calculations inside the live-v3 boundary.

| Rule | Evaluation and identity |
|---|---|
| `ContestStatusTransitions` | Use `contest:start`, `contest:freeze` and `contest:finish` on observed phase changes, independent of scoring mode. Start and finish use zero and contest duration. A frozen running state uses the configured freeze offset or the observed offset if unscheduled. A coalesced finish alone cannot establish a historical freeze. |
| `AllProblemsSolved`, `AllTeamsSolvedOneProblem` | Each ICPC rule owns one `contest` subject. Every visible problem or team must have a visible acceptance. Choose the last of the first acceptances by judgement time (fallback submission time), breaking ties by submission time and ID. Reevaluate on changes to coverage or visibility. Losing coverage yields an explicit empty outcome. Regaining it restores the same identity. |
| `ProblemFirstSolved` | Gaining first-solve status yields a [candidate](../api/src/test/resources/contracts/v1/first-solve.json) under `submission:{id}`. Losing it or observing a judged non-first submission yields a successful empty outcome. This covers a replay that starts with a corrected verdict. Restoration reuses the key. |
| `RejectedSubmissions` | A changed ICPC verdict evaluates `submission:{id}`. Include strictly earlier visible attempts by this team across all problems, as observed at judgement. An earlier acceptance or an accepted current run yields an explicit empty outcome. Use the team's rank after judgement for priority. |
| `RankingChange` | A new verdict that changes solved status yields a transition under `submission:{id}:solved` or `submission:{id}:lost`. A verdict without a transition yields an empty result on the submission. |
| `RankPredictor` | Evaluate `submission:{id}` on its first observation only when pending. Use live-v3's optimistic row for that team and normal rows for rivals. Skip projections for multiple pending attempts on one problem. At or after freeze, use the team's actual rank for a submission notice. A later judgement leaves the prediction alone. |

Candidates carry stable team, problem and submission IDs, message references, priority, tags and the original tested time or submission time. The dependencies include the effective metadata position, prior submission revision when available, previous input head for the standings context and triggering input. Sequence references belong to the generation identified by the write. The API records the originating session. Consumers see reconciled commentary. The underlying evaluations remain internal.

### Optional source worker

Run [`SmallFixAfterAccepted`](../README.md#run-the-optional-source-worker) alone on an optional Katalyzer process. It indexes visible ICPC submissions by team and problem. A visible acceptance is paired with the latest visible incorrect attempt submitted strictly earlier, breaking ties among eligible attempts by greatest submission ID in string order. Revisit affected pairs after late submissions, corrections and changes to visibility. The subject and logical key are both `submission:{acceptedId}`.

Compare all advertised archives in order, including file name lines and UTF-8 text lines. A line insertion, deletion or substitution costs one. At most two edits produce one normal-priority message tagged `small-fix`. Larger changes produce an empty outcome. A formerly positive subject that is now judged incorrect or has lost its qualifying predecessor also gets an explicit empty outcome. Unavailable files defer work. The worker checks archive and entry hashes before comparing. It never sends source text to the commentary stream.

The worker replays through the current feed head before evaluating the latest pair for each subject. It prefers recent work, periodically checking for new input. A SHA-256 `inputKey` covers the rule assignment, both normalized runs with verdicts, and the ordered file names, sizes and SHA-256 hashes grouped by archive. Matching manifests allow reuse without downloading the ZIPs again. The worker writes a fresh outcome with current generation dependencies even on a cache hit. On restart it recovers receipts, skips durable work and reconstructs unresolved gaps from the event feed.

`sequence` identifies the change that triggered the evaluation. For a final snapshot of a subject, `evaluatedThrough` also identifies the feed head the worker checked. The API rejects a new stale snapshot with HTTP 409 `input_advanced` and the worker refreshes its input. An identical retry still succeeds. At activation an optional worker's final snapshots for the boundary can be applied despite unrelated gaps. Ordinary partial replay stays private. If the owner released before activation, a matching registration recovers those snapshots. A late snapshot on the active generation reconciles just its subject. Only contiguous completed ranges advance the checkpoint.

### Subjects, outcomes and identity

Katalyzer owns the meaning of a rule's result. AutoAnalyst persists its evidence, reconciles its outputs and maintains visibility and publication history. A completed outcome identifies the contest, rule, **subject** evaluated, input generation and position, rule version, effective configuration, dependencies, provenance, and zero or more commentary items. Include worker session or job provenance. Separate a completed result containing zero items from a failed or incomplete evaluation.

The subject defines the scope a successful replacement can reconcile. Each automatic commentary item has a rule-defined **logical key**. Enforce uniqueness on `(contestId, ruleId, logicalKey)` across generations. The API assigns a separate persistent external commentary ID. Neither worker, generation, input sequence, rule version, wording, priority nor tags determine identity.

| Rule | Example logical key | Meaning |
|---|---|---|
| `ProblemFirstSolved` | `submission:102` | This submission is the first solve. Another submission has a different identity. |
| `RankPredictor` | `submission:102` | Prediction made while this submission was pending |
| `SmallFixAfterAccepted` | `submission:104` | A small fix culminating in this acceptance |
| `AllProblemsSolved` | `contest` | Every problem has been solved by at least one team |

Rules with multiple distinct observations per subject need stable discriminators. A submission losing and regaining first-solve status retains its original identity. A human note has its own persistent identity and revision history independent of automatic rules.

### Reconciliation

Full startup and recovery apply the same analytical rules. Preserve original contest times. There is no rebuild-start cutoff. This includes all valid historical messages when starting mid-contest and new messages discovered after an outage. Staged candidates are reconciled before they reach consumers.

| Evidence | Action |
|---|---|
| New valid observation | Commit once to the external commentary feed when eligible to become visible. |
| Same identity and unchanged result | Keep the existing ID and feed history. Do not reannounce. |
| Same identity, corrected result | Record a revision and update the existing external object if its public representation changes. |
| Successfully reevaluated equivalent subject, previous item explicitly invalidated or no longer produced | Retract the affected item. Preserve its history and any unrelated items. |
| Missing historical context, unavailable input, disabled or lagging rule, failed job | Preserve the prior observation. Mark it unverified when its validity is uncertain. Silence alone cannot invalidate it. |

Use the same evaluation machinery for new and historical inputs. There is no separate `validate()` method. Validity, reproducibility, priority, cost, newsworthiness and prior feed entry are independent. A rule upgrade can invalidate a result even if no upstream object changed.

At replacement activation, collapse completed results by rule and subject. Apply explicit negatives and positive candidates before marking any remaining unconfirmed automatic messages `unverified: true`. This includes observations with missing historical context and results awaiting optional workers. A later confirmation clears the flag. These status changes create internal revisions and preserve the public message, ID, `enteredFeedAt` and external cursor. Human notes and withdrawn messages are outside this pass. Repeating the same reconstruction leaves revisions unchanged.

- A rank prediction made while a submission was pending can remain a correct historical observation after a WA. A replay containing only the WA cannot reconstruct the original prediction. Use retained history where available.
- For `SmallFixAfterAccepted`, reuse requires the same accepted submission, relevant preceding incorrect attempt, verdicts, source contents and compatible algorithm and settings. Check that the preceding attempt is still the correct one. An unchanged source URL alone proves nothing. Missing files defer evaluation. A completed analysis finding a large diff is a valuable negative result.
- A team genuinely led before a rejudgement. Keep the observed transition. A temporary lead created solely by out-of-order reconstruction must not escape staging.

### Commentary revisions in M3.2

Use the [internal commentary routes](../api/src/main/kotlin/org/icpclive/autoanalyst/api/CommentaryRoutes.kt) under `/api/v1/contests/{contestId}` after activation. While waiting for first activation these resources return HTTP 503. Each [revision](../api-model/src/main/kotlin/org/icpclive/autoanalyst/model/v1/Commentary.kt) carries its stable ID, revision number, recording time, original feed entry time, origin and complete content.

| Internal request | Behavior |
|---|---|
| `GET /commentary` | Latest revision per visible identity in ID order. Use `includeRetracted=true` to include withdrawals. |
| `GET /commentary/{id}` | Current revision, including the correction text for a withdrawn item. |
| `GET /commentary/{id}/history` | All revisions in ascending order, including original wording. |
| `POST /commentary` | Create a [human note](../api/src/test/resources/contracts/v1/note-write.json) with `requestId`, `author` and `note`. Omit `expectedRevision`. |
| `PUT /commentary/{id}` | Require `expectedRevision` and a fresh `requestId`. Replace the complete note, explicitly send `note: null` to withdraw it, or replace a withdrawn note to restore it. |

A request ID belongs to one contest. Retrying the same target and payload returns the original receipt. Reusing the ID for a different operation, editing a stale revision or attempting to edit a rule-owned item returns HTTP 409. Unknown contests and items return HTTP 404. Invalid writes return HTTP 400. Authors identify the editor of each human revision and are client-supplied.

Notes accept canonical references and iCAT shorthand. Resolve `#t` by exact team ID and `#p` by unique problem label against visible metadata. Reject unknown or ambiguous references and invisible submission IDs. Keep canonical `message` and its iCAT rendering `analystMessage` together in [each revision](../api/src/test/resources/contracts/v1/note-content.json). Use canonical tokens where shorthand cannot round-trip. The human tag is assigned by the API.

The [reconciler](../api/src/main/kotlin/org/icpclive/autoanalyst/api/Reconciliation.kt) uses the current rule version and settings to select outcomes. During first activation it takes the last evaluation by sequence for each rule and subject covered through the boundary. This eliminates intermediate claims before allocating IDs. Optional workers that finish later reconcile their prefix when their checkpoint reaches the boundary. A newer live evaluation for the same subject takes precedence. An empty completed result withdraws only the keys in its scope. Missing coverage leaves prior observations intact.

The contest-scoped identity persists across revisions. A revision with an external position is also a durable feed entry. The API locks the contest's commentary counter after locking the generation and holds it through commit. It allocates a position for the first visible revision and subsequent public changes, including withdrawals and restorations. A priority or rendering change alone records an internal revision. Identical content adds no revision. Revision history, request receipts, position allocation and any activation or live result that caused them commit together. M3.3 adds the internal analysis feed and M3.4 exposes the external log over HTTP.

### External feed and corrections

Preserve these existing read-only paths with their literal contest segment.

```http
GET /api/contests/contest/event-feed
GET /api/contests/contest/commentary
GET /api/contests/contest/commentary/{id}
```

The external feed carries only CLICS commentary events in NDJSON. The collection and item endpoints expose current external representations. Never send internal controls, raw contest updates, source references or staging results there.

M3.4 uses the pinned live-v3 [CLICS 2023-06](https://ccs-specs.icpc.io/2023-06/contest_api#commentary) serializer to construct the [public event](../api/src/test/resources/contracts/v1/external-note.json) when a revision enters the feed. PostgreSQL stores this projection and its opaque UUID token alongside the revision in the same transaction. The event and its `data` object share a string ID. The collection and item endpoints return the latest public `data` per ID, including withdrawals. An internal-only edit cannot change the public representation or its token. Earlier events keep their original contents even after a start-time correction or serializer upgrade.

The payload uses canonical team and problem references, explicit team, problem and submission ID arrays, and no analyst identity (`source_id` is null). Preserve the legacy importance tags. Breaking items use `importance-breaking`, other human notes use `importance-analystmessage`, and automatic items of normal and low priority use `importance-normal` and `importance-whatever` respectively. Compute `time` from the observed contest start plus `contest_time`. Before an actual start is known, capture the current time when creating the event.

All three routes return HTTP 503 until the first activation commits and while source synchronization blocks visible reads. Unknown commentary IDs return 404. A request without a token replays the complete public history. For [reconnection](https://ccs-specs.icpc.io/2023-06/contest_api#reconnection), look up a single `since_token` in this contest's committed events. Resume strictly after its position or return 400 for an unusable token. The connection stays open, sending blank lines after replay and every ten idle seconds. A blank line has no synchronization meaning. See the [broadcast example](../README.md#receive-broadcast-commentary).

`enteredFeedAt` is nullable until the first transaction committing the commentary to that feed. Preserve it across edits, retractions, restorations and rebuilds. It records no individual client's receipt. Eligible visible messages enter automatically without an editorial approval workflow. A revised external object retains its ID and submission references and receives a fresh event token. A separate newsworthy correction has its own identity.

**Retract by updating the original message under the same ID.** Retain the original wording internally. Use explicit correction text even if the external representation also carries tags. The legacy live-v3 [CLICS handler](https://github.com/icpc/live-v3/blob/7ecd7152ef/src/cds/plugins/clics/src/main/kotlin/org/icpclive/cds/plugins/clics/ClicsModel.kt#L338-L345) removes a deleted object before a [required lookup](https://github.com/icpc/live-v3/blob/7ecd7152ef/src/cds/plugins/clics/src/main/kotlin/org/icpclive/cds/plugins/clics/ClicsModel.kt#L68-L73). The [v3 pin](https://github.com/icpc/live-v3/blob/4db3b0c158615927499b23172a3906bbbe507d16/src/cds/plugins/clics/src/main/kotlin/org/icpclive/cds/plugins/clics/ClicsModel.kt#L65-L67) silently skips the deletion notification. The [analytics service](https://github.com/icpc/live-v3/blob/4db3b0c158615927499b23172a3906bbbe507d16/src/backend/src/main/kotlin/org/icpclive/service/AnalyticsService.kt#L234-L235) can replace a comment by ID. Already displayed broadcast text cannot be recalled reliably.

**Example.** South's submission 102 solves A first. Its commentary has ID 501 and key `submission:102`. During an outage the verdict changes to WA and North's submission 103 becomes the first solve. At activation, update 501 to say South no longer holds the first solve. Create the North message under `submission:103` if absent. Replaying the same history again emits neither change. If a rule bug caused the error, the wording must not imply a rejudgement.

## Historical recomputation

A standalone Katalyzer CLI job runs finite replay without subscribing to live updates. Use `katalyzer recompute --config recompute.yaml` with a [job file](../examples/config/recomputation/small-fix.yaml). The [operator instructions](../README.md#recompute-historical-commentary) cover offline validation, reports and retries.

```yaml
configDirectory: ..
recomputation:
  jobId: review-fixes-01
  from: "2:00:00"
  to: "4:00:00"
  teams: ["42", "53"]
  problems: ["bridges"]
  dryRun: true
rules:
  - type: SmallFixAfterAccepted
    version: v1
```

1. Register a temporary job with a fixed generation, upper input sequence, scope, rule versions and configuration. Omitted filters cover the available history up to that boundary. A job has scoped staging authority only. It cannot assume live ownership, advance the live checkpoint or gate activation.
2. Replay the necessary earlier history through the fixed boundary, then close the stream. Scope determines **which outcomes can change**. A solve at 02:05 may require the WA at 01:55 even when the interval starts at 02:00. Use half-open intervals and reject filters a rule cannot evaluate correctly.
3. Stage outcomes, including successful negative ones. Record progress and input identities independently of live processing. An interrupted job can reuse compatible staged work. A dry run reports proposed changes without applying them.
4. Only a successfully finished job may apply results. Recheck the generation, rule authority, input versions and intervening live changes. Preserve newer or conflicting outcomes for reevaluation. Reconcile only successfully covered subjects. An interruption during application must not leave half the job visible.

### Job protocol in M7.2

All operations use the internal contest base. Job IDs follow the worker ID syntax and are unique within the contest. Only the API reads and writes PostgreSQL. Use the trusted internal listener for these operations.

| Request | Behavior |
|---|---|
| `POST /recomputation-jobs` | Register `jobId`, the normalized rule assignments, `scope` and `dryRun` (default true). The current worker target must be active. Record the generation, its current head and the current owner session for each selected rule, including absent owners. Identical requests return the same boundary and staged subjects or the completed report. Changing the request under an existing ID returns HTTP 409. |
| `GET /generations/{generationId}/event-feed?through={throughSequence}` | Read from zero up to the inclusive registered head, even if ingestion has advanced. The optional limit must lie between the activation boundary and the current head. The client requires contiguous positions, the exact final marker and EOF. |
| `POST /recomputation-jobs/{jobId}/results` | Privately store batches of 1–100 final outcomes. Validate assignment, input bounds and scope against the pinned submissions. Keep one immutable outcome per rule and subject. Identical retries succeed. A changed result conflicts. |
| `POST /recomputation-jobs/{jobId}/finish` | Supply the exact completed subjects, deferred subjects and registered upper sequence. Verify coverage, authority and intervening writes. Save a [report](../api/src/test/resources/contracts/v1/recompute-report.json) in the same transaction as any changes. Repeating the same finish returns that report. |

The CLI uses the live rule engine and source comparison logic. It retains the latest explicit evaluation of each subject through the pinned head. Team, problem and half-open time filters select the subject submission by ID and contest time. Earlier attempts and other teams remain available as inputs. Contest transitions and contest-wide milestones reject filtered jobs. A source comparison reads privileged manifests and archives afresh unless that job already staged the subject. A missing archive defers the comparison. A rule that produces no evaluation leaves its prior observation alone.

Registration and finish serialize with ownership changes and generation updates. A replaced generation fences unfinished work with HTTP 410. An owner change conflicts for the affected rule. A result written since registration by a live worker or another applied job conflicts for that subject, including a result with no candidates. Input checks cover changed submissions, both old and new positions of potential source predecessors, changes on the same first-solve problem, and any new input for contest-wide subjects. A metadata change conflicts across the job. Historical observations retain their original standings context.

The API uses the ordinary commentary comparison for previews and application. A dry run allocates no commentary IDs, revisions or feed positions. A live application changes only covered, nonconflicting subjects, under the commentary journal lock. Both feeds and the job report commit together. Applied outcomes take precedence over late results and worker replay through the job's head in that generation. Newer live input remains eligible. Job state never advances a worker checkpoint or grants ownership.

An interrupted job can resume with the same ID and effective configuration. A completed job is immutable, including a preview or a report with deferred work. Applying after a preview or retrying unresolved subjects requires a new job with its own boundary. A rule version or configuration change alone never retracts an observation. Automatic reanalysis on rule upgrades remains outside M7.2.

## Scoreboard

One authoritative worker computes standings using `live-v3` and submits **complete, compressed, versioned AutoAnalyst snapshots**. Include generation, highest incorporated input sequence, scoreboard revision, contest time, generation timestamp, ordered team IDs and ranks, scores, penalties, per-problem results, pending counts, and potential ranks and time margins where applicable. Preserve scoring-system distinctions and explicit units. The API owns team and media metadata independently of the scoreboard worker.

Replace the latest snapshot per generation atomically. Accept identical retries and reject regressions in input position, stale revisions or stale sessions. A revision can advance without a new input sequence because hypothetical solve times change. The latest snapshot is enough for ordinary reads. A feed invalidation refers to a revision, without storing every scoreboard in the feed.

- After an idle period, refresh immediately on a relevant change. Coalesce bursts with a default minimum of **2 wall-clock seconds** between updates.
- Schedule a time-based refresh every **contest minute** while the clock advances. Coalesce ticks during accelerated replay. Once the clock stops, judgements, rejudgements and other changes still trigger updates.
- Keep one calculation in flight, based on consistent immutable state. Schedule a follow-up if changes arrive meanwhile. Keep ingestion and rule processing independent.
- Suppress intermediate snapshot submissions during replay. Produce a complete snapshot at the activation boundary even if rate limiting would delay it.

### Staged snapshots in M2.2

Katalyzer reconstructs one native state per generation. It applies live-v3 computed data in stream order, including visibility, first solves and IOI score differences. The API has already applied freeze filtering, so the worker preserves verdicts released on thaw. After the client verifies a complete replay, the scoreboard owner starts a single publisher with that immutable state. Later completed batches replace any queued calculation. The publisher retries the same revision, timestamp and contents after a transient failure.

`GET /generations/{g}/scoreboard` returns the [latest v1 snapshot](../api/src/test/resources/contracts/v1/scoreboard.json) for an explicitly selected generation. Before the first submission it returns HTTP 404 with `scoreboard_unavailable`. A replacement worker reads the latest revision and starts with the next one after rebuilding from zero. Only the internal listener exposes staged standings.

`PUT /generations/{g}/scoreboard` takes gzip-compressed JSON with `workerId`, `sessionId` and `snapshot`. The API limits decompressed requests to 16 MiB. It locks the current session and generation, checks the input position, team and problem IDs and scoring format, and stores one snapshot in PostgreSQL. The receipt contains `revision` and `throughSequence`. An identical retry by the owner returns the same receipt. Invalid snapshots return HTTP 400, conflicting writes return 409 and retired generations return 410. A snapshot never advances a worker checkpoint.

Rows follow native ranking order, including ties and rank zero for out-of-contest teams. Each row carries the native total score, `penaltyMs` and ordered per-problem results. ICPC cells report wrong and pending attempts, solve time or latest attempt time, and first-solve status. For each unsolved problem of a ranked team, the worker adds a hypothetical acceptance at the snapshot contest time and asks the native calculator to rerank the field. `potential.marginMs` is the penalty advantage over the next ranked competitor with the same score, including zero for a tie. It is null when there is no such competitor. IOI cells report score, total and pending attempts and first-best status.

## Code Analyzer and file mappings

Team backup collection and Git remain separate from contest ingestion. The analyzer detects language, file modifications, editor autosaves and line changes. A useful observation may have no Git diff. Persist raw observations independently of problem attribution and contest generation.

Run one Kotlin process with independent collection and analysis coroutine loops. Support CDS backup downloads, local directory capture and simulation from recorded Git history. Use native Git through argument-based subprocess calls. Preserve the last successful team snapshot on failed fetch or extraction. Commit a structured manifest of capture time, file paths, sizes, modification times and autosave evidence alongside contents. Git alone loses filesystem timestamps.

Collection continues through API outages and slow analysis. Process immutable commits in order, diff explicit revisions and retain the last acknowledged position so restart can drain pending history. No broker is needed. A standalone scan must not recount a historical diff. Extract observations separately from the initial deterministic inference engine. Future source matching or AI analysis can propose revisions independently.

### Observation batches

Submit transactional, idempotent batches identified by `(contestId, collectionSource, batchId)`. The Git collector uses a commit hash as its batch ID and retains the tag for revision links. A standalone scan supplies a stable ID of its own. The collector retains unacknowledged batches for retry. The following example uses `PUT /edit-batches/{batchId}`.

```json
{
  "source": "team-backups",
  "capturedAt": "2026-03-15T10:35:15Z",
  "edits": [
    {
      "teamId": "42",
      "path": "src/main.cpp",
      "languageId": "cpp",
      "modifiedAt": "2026-03-15T10:35:12Z",
      "fileSizeBytes": 4281,
      "lineCount": 142,
      "linesAdded": 12,
      "linesRemoved": 3
    }
  ]
}
```

Repeating an identical batch succeeds without creating duplicate observations. Different contents under the same identity conflict. A new inference about an old file is independent of batch ingestion. A changed extraction of the same historical observations needs an explicit revision policy before it can replace them. A fresh batch ID alone would double count edits.

### Inference and manual decisions

Identify a file by contest, team and relative path. Use official contest metadata from the API. Collector settings, extensions, common filename decorations, problem keywords and team-specific strings stay in local configuration. Preserve the behavior and priority of the [existing guessing algorithm](https://github.com/icpc-live/autoanalyst/blob/7753fa6bfd858347cfae1ab0eec5e70361635983/code_analyzer/analyzer.py#L278-L398), including exact keyword and problem-label matches, directory matches, partial matches and approximate matches. A team-specific decoration changes inference. It has no authority to force a mapping.

An inference records the proposed problem ID, method, algorithm version, configuration identity, evidence references and recording time. It can arrive asynchronously and be revised as new evidence becomes available. Retain Git commit, path and content references for later source matching or AI analysis. No AI service is required for ordinary activity tracking.

Inferred and manual mappings have separate histories. Each has a recording time and an effective contest interval `[from, to)`. Omitted bounds extend through the corresponding ends of contest history. By default a decision applies retroactively to the entire file history. Within one layer, resolve changes to a single effective decision per instant while retaining superseded revisions. Evaluate the mapping at **the time of the edit**.

| Manual decision at that instant | Effective attribution |
|---|---|
| Assign | Specified problem, regardless of the latest inference |
| Ignore | Excluded from problem activity, raw observation retained |
| No override or override cleared | Latest applicable inference, otherwise unclassified |

An ignored file is deliberately excluded. An unclassified file is a candidate for investigation. Preserve the operations of [forceFile](https://github.com/icpc-live/autoanalyst/blob/7753fa6bfd858347cfae1ab0eec5e70361635983/code_analyzer/forceFile.py) and [ignoreFile](https://github.com/icpc-live/autoanalyst/blob/7753fa6bfd858347cfae1ab0eec5e70361635983/code_analyzer/ignoreFile.py) through the API and support clearing an override.

**Example.** Team 42 reuses `main.cpp` for B after 00:35. At 01:00 a match against submitted source can assign B starting at 00:35 without changing earlier work on A. A manual ignore from 00:40 to 00:45 masks the inference for exactly that interval. Clearing it exposes the latest applicable inference, including revisions received while the override was active. Invalidate both the old and new problem views for the affected interval.

## Activity and timeline

Compute aggregates on demand from observations, effective mappings and contest data. Derive latest-edit timestamps from the same inputs. The API provides defined metrics with team, group, problem and time filters. Presentation details belong to iCAT.

| Resource | Meaning |
|---|---|
| `GET /edits` | Individual edit observations with attribution, file statistics, Git references and pagination |
| `GET /files` | Known paths, inferred and manual mappings, effective assignment and filters for unclassified or overridden files |
| `GET /activity` | Time buckets by supported dimensions, including active teams, edit counts, added and removed lines, submissions and visible verdict counts |
| `GET /teams/{teamId}/activity` | Per-problem activity, latest edits, submission status and most recently edited unsolved problems, including ties |
| `GET /problems/{problemId}/activity` | Teams editing, submitting and solving the problem, with per-team details |
| `GET /timeline` | Contest-wide chronological observations, filterable by team, problem and contest-time interval |

The API returns nonempty buckets aligned to contest start. Count each visible submission once at submission time using its current result. The timeline retains the individual transitions. Resolve the file assignment at each edit time. Exclude ignored observations from aggregates and retain them for inspection in the raw history.

Count distinct editing teams in a bucket independently from edits and changed lines. The legacy [activity query](https://github.com/icpc-live/autoanalyst/blob/7753fa6bfd858347cfae1ab0eec5e70361635983/www/activity_data_source.php#L42-L56) counts teams even though [CodeActivity.php](https://github.com/icpc-live/autoanalyst/blob/7753fa6bfd858347cfae1ab0eec5e70361635983/www/api/CodeActivity.php) calls the result `num_edited_lines`. Do not infer development time from gaps between edits as a general metric. Preserve legacy estimates only for compatibility where required.

### Historical interpretation

`contestTime` locates an observation in contest history. `recordedAt` records when AutoAnalyst learned it. A feed sequence orders committed changes, even when timestamps tie. `enteredFeedAt` has the narrower external commentary meaning defined above.

The timeline uses contest time with a stable tie-breaker. If an inference recorded at 01:00 identifies the file edited at 00:15, the corrected attribution appears at 00:15. Clients discover the change through a new analysis feed event. A historical time cursor alone cannot discover such a correction.

- Show the current interpretation of each observation. Keep identities and accessible revision history, including human edits and mapping changes.
- Preserve observed submission and effective verdict transitions, including rejudgements. A real AC followed by WA is distinct from an erroneous analytical claim.
- Show verified and explicitly marked unverified commentary. Hide retracted commentary by default and allow `includeRetracted=true`. Show the latest corrected version with revision metadata. Internal operational events do not belong in the ordinary timeline.
- Individual history is available by identity. Arbitrary reconstruction of the entire timeline as known at a previous wall-clock time or feed sequence is outside this contract.

## Feed persistence and synchronization

All three feeds are durable. Persist a visible resource change and its corresponding feed records in the same transaction. Sequences reflect commit order within each feed. A database-generated ID alone cannot provide this invariant. If 102 commits before an in-flight 101, advancing a cursor to 102 could skip 101 permanently. Serialize position allocation through commit per feed, for example with a transactional counter row. Treat upstream tokens, worker positions, scoreboard revisions, external tokens and analysis feed positions as different values.

### Analysis feed payloads

Use one policy per resource type. Consumers receive only changes to visible state. Private staged results and dry runs must never reach ordinary subscribers.

| Event kind | Examples | Client action |
|---|---|---|
| Complete resource | Team, problem, submission with verdict, commentary revision, file mapping | Replace by ID |
| Invalidation or reference | Scoreboard revision, edit batch receipt, affected team/problem/time ranges, large analysis artifact | Mark affected resources stale and retrieve current representations as needed |
| Lifecycle | Generation activated, worker status changed | Update status and refresh affected resources |

Include sufficient scope to invalidate previously displayed data. A generation change must replace or invalidate all affected cached collections, including objects absent from the replacement. No raw submission files are embedded. A notification about a derived view does not guarantee that an old revision of the view remains retrievable.

M3.3 defines the following [v1 frames](../api-model/src/main/kotlin/org/icpclive/autoanalyst/model/v1/AnalysisFrame.kt). Each durable frame has a contest-wide `sequence`. The API allocates it by updating the contest's `analysis_stream` row and inserts the JSON frame into `analysis_event` in the same transaction as the visible change. The counter lock lasts through commit. Rollback releases the position for reuse.

| `type` | Meaning and client action |
|---|---|
| `generation-activated` | Clear the previous generation's cached collections. The following events populate the visible state, submissions and current commentary, including withdrawals. |
| `state` | Replace the active contest state from `data`, including the generation, teams and problems. Refresh worker lag against the new input head. |
| `contest-head` | Metadata is unchanged. Replace `generation` and refresh worker lag. |
| `submission`, `submission-removed` | Replace the run from `data` or remove `submissionId`. Metadata changes can hide or reveal submissions. |
| `commentary` | Replace by `data.id`. Apply internal priority edits, corrections, retractions and restorations in revision order. |
| `scoreboard` | Invalidate the scoreboard. The frame identifies the generation, revision and worker input position covered by the snapshot. |
| `edits` | Invalidate timelines, files and activity. The batch receipt identifies the collection source, batch ID and observation count. |
| `file-mapping` | Invalidate the file identified by `teamId` and `path` and all affected activity and timelines. |
| `workers` | Refresh the worker directory after a session, received position or checkpoint changes. Check heartbeat freshness through the directory. Timestamp-only heartbeats generate no events. |

The initial activation transaction records the visible snapshot after reconciliation. Subsequent input batches record the final visible changes to each affected run. Fetch submission history separately for intermediate revisions. Refresh affected timelines, including those for the current generation after activation. For a `file-mapping` event, refresh both the former and new problem views. iCAT invalidates all open activity, timeline and file queries because the changed path may affect multiple historical intervals.

### Connecting and reconnecting

Initial synchronization and reconnection use the same NDJSON procedure. Use `GET /analysis-feed` from sequence zero for a new client or `GET /analysis-feed?after=18422` for a client retaining the corresponding applied state.

1. Capture the current committed upper sequence. Replay through it in order. Continue retaining concurrent commits.
2. Emit a connection-specific `sync-complete` marker with that boundary. This marker is independent of the one used for worker activation and consumes no persistent event position.
3. Continue with later events without gaps. Delivery is at least once. Deduplicate by position, apply replacements idempotently and advance the local cursor only with successfully applied state, including outstanding invalidations.
4. Use the same state handlers during replay and live operation. Suppress historical notification sounds and pop-ups. Coalesce repeated invalidations and fetch each needed current resource after synchronization. Recheck revisions to prevent a delayed fetch from overwriting a more recent update.

```jsonl
{"sequence":18423,"type":"scoreboard","operation":"invalidate","generation":17,"revision":127,"throughSequence":956}
{"sequence":18424,"type":"workers","operation":"invalidate"}
{"type":"sync-complete","throughSequence":18424}
{"sequence":18425,"type":"generation-activated","generation":18}
```

The server reads bounded pages and releases the database connection before writing to the socket. It sends a blank line after ten idle seconds. The Kotlin client checks consecutive positions and the replay marker. On unexpected EOF or a gap, the consumer reconnects explicitly from its last applied sequence. A gap in stored history terminates delivery and requires investigation.

The cursor remains valid across ordinary API restarts and generation replacements. A client that loses its local state must replay from zero. Retain the complete log by default. Never silently skip missing history. The [recovery runbook](generation-recovery.md#5-protect-feed-continuity) covers exceptional loss of feed continuity.

External commentary tokens have their own durable ordering. A valid `since_token` resumes the CLICS feed with at least the changes since that token. Reject an unusable token with HTTP 400. Reconnecting external clients can see an event more than once. A retry of an unchanged analytical result must never create an additional external event.

## iCAT workspaces

Build a React and TypeScript single-page application with Vite. Use declarative React Router routes under `/icat/contests/{contestId}/`, including ordinary pages for teams, problems, submissions, commentary, scoreboards, files, activity, timelines and status. Use stable IDs and shareable query filters. Preserve links, new tabs, browser history, scroll positions and drafts. One analysis feed per tab survives route and panel changes. No cross-tab worker is required.

**The workspace is composed of independently configured panels.** Use FlexLayout for IDE-style docking. Render presets and saved workspaces with the same components. Give each panel a stable instance ID. Persist a versioned workspace containing the library's layout model and separate iCAT panel configurations. Keep geometry independent of data and interaction state. Standalone pages can use the same components.

| Preset | Initial arrangement |
|---|---|
| Classic overview | High priority above all entries on the left, human commentary above important submissions on the right |
| Two columns | Important events and human commentary side by side |
| Scoreboard and commentary | Standings alongside selected feeds |
| Activity | Editing activity and related contest events |

Preserve the classic filters. High priority means `BREAKING` (legacy priority ≤ 0). Important submissions are automatic items with a submission and `BREAKING` or `NORMAL` priority (legacy priority ≤ 2). Important events combine the two. Support independent filtering, sorting, pinning and pausing. Pausing freezes one panel's presentation while ingestion continues. Resume without losing the reading position. Support adding, removing, moving, resizing, tabbing and maximizing panels, named local layouts and reset to presets. Locking and layout import/export are desirable. Linked panels, managed floating windows and server-side sharing can wait.

| State | Owner and lifetime |
|---|---|
| Normalized contest resources, synchronization status, cursor and outstanding invalidations | Zustand in memory. A TypeScript synchronizer outside React applies the feed and batches rendering during replay. |
| Activity, history, detailed evidence and other parameterized reads | TanStack Query as needed, invalidated by scoped changes. Avoid two authoritative copies of the same resource. |
| Named workspaces, preferences and analyst display name | Separate Zustand store with selective `localStorage` persistence |
| Drafts, pinned items and temporary panel state | Interaction state scoped to contest and tab, with `sessionStorage` for reload survival |
| Transient component state | Local React state |

Use Mantine controls, CSS Modules, shared CSS variables and container queries. Favor compact layouts, tabular numbers, keyboard interaction, consistent problem colors, text or icons alongside verdict colors, and light and dark themes. Use TanStack Table for general tables and a semantic HTML scoreboard where simpler. Local sorting never changes official ranks. Introduce TanStack Virtual only for lists that need it.

Use Apache ECharts for interactive charts. Preserve horizontal zoom, panning, tooltips and links from activity bars and submission markers to relevant teams or submissions. Keep zoom and selection through incoming updates and resize charts when a panel becomes visible or changes size. Bundle assets locally. Consider custom SVG or D3 only for a demonstrated gap.

## PostgreSQL and artifacts

PostgreSQL is the sole database. Use Jdbi with parameterized SQL, JDBC and HikariCP inside `api`. Keep blocking work off Ktor's event loop. Domain operations define transaction boundaries across persistence functions. Use explicit relationships, scoped uniqueness and a traceable origin for every write. Stable identifiers and references must survive a change of generation.

| Scope | Retained state |
|---|---|
| Contest | Analyst notes, logical commentary identities and revisions, external events, analysis feed, edits, file decisions, source references, rule ownership and job history |
| Generation | Tuned input history, visibility-safe original metadata, configuration revision, AutoAnalyst sequence, current state, latest scoreboard and worker checkpoints |
| Rule evaluation or job | Subject, dependencies, input boundary, rule version and settings, session or job ID, staged outputs and accepted outcome history |
| Artifact | Immutable bytes, content hash, size and media type, referenced by contest-scoped records |

Keep frequently queried IDs and times in relational columns. Versioned event payloads and variable analytical evidence fit `JSONB`. PostgreSQL [range constraints](https://www.postgresql.org/docs/current/rangetypes.html#RANGETYPES-CONSTRAINT) can prevent overlaps within each current mapping layer. [Partial unique indexes](https://www.postgresql.org/docs/current/indexes-partial.html) can enforce one active generation, one live rule owner and one current revision in their respective scopes. Physical schema and partition choices remain separate from these invariants.

### Schema lifecycle

Start each contest or rehearsal with an empty database. Keep a single canonical `schema.sql` on `master`. No incremental migrations live there. Initialize an empty database once and establish its Flyway baseline. On a contest branch keep that starting schema fixed and add forward-only numbered SQL migrations. At API startup validate the history and apply pending migrations automatically before serving requests. Stop on failure. Never reset data as a startup or repair strategy.

Gradle packages [the canonical schema](../api/src/main/resources/schema.sql) as `db/migration/V1__schema.sql`. Using a versioned SQL baseline ensures Flyway checks its checksum on restart. Keep the file unchanged for the lifetime of a contest database. Place contest-only upgrades in `api/src/main/resources/db/migration/` starting with `V2__description.sql`. The API refuses to adopt an unmanaged nonempty `public` schema or start against versions newer than the deployed branch. Validation of YAML and mounted files remains offline.

Before bringing general changes back to `master`, fold the contest migrations into the canonical schema and compare a fresh database with an upgraded one. Keep the contest branch for reopening its database. No legacy MySQL importer is planned. Schema upgrades, payload evolution and contest reconstruction are separate operations.

### Binary storage

Use a pluggable artifact interface with PostgreSQL `BYTEA` as the sole initial backend. Preserve original submission archives, entry boundaries, names and bytes. Keep artifact references and ordinary metadata separate from reads of binary contents. Deduplicate immutable content by SHA-256. Distinguish an archive digest from file-content digests so compression changes alone need not trigger source reanalysis.

Code Analyzer retains backup history in Git. Keep repository, commit and path references with the relevant observations. Preserve Git repositories independently of PostgreSQL backups. Small structured results can live in PostgreSQL alongside references to large artifacts. Additional storage backends and AI processing are optional.

### Submission source collection and manual retry

M7.1d implements [non-blocking reads and manual retry](../README.md#collect-submission-sources). Collection defaults to disabled. The internal GET returns `UNAVAILABLE`, [`DOWNLOADING`](../api/src/test/resources/contracts/v1/submission-files.json), `FAILED` or `AVAILABLE`. A separate GET by zero-based archive index returns the original ZIP bytes. Both check submission visibility against the active generation or the worker's explicitly selected target generation and its visible prefix. A stale worker target returns HTTP 410.

When collection is enabled, the API discovers archives exclusively through live-v3 `RunInfo.sourceFiles`. Queue downloads as soon as references appear, even for pending submissions. Use a background downloader with configurable concurrency (default four). Collection must never delay ingestion, generation activation or ordinary commentary. Keep source URLs, credentials and bytes out of the scoring feed, iCAT and public commentary.

Assume a submission's sources are immutable within a contest. Reuse successfully stored files by contest and submission ID across restarts, forced rebuilds and recomputation, even if the URL changes. Do not revalidate them upstream. Compare stored content digests for analysis reuse. An upstream replacement under the same submission ID will go undetected.

Use a finite retry budget per archive. The default is one initial attempt and three retries. Persist the failure count and completed archive prefix across restarts and rebuilds. Rediscover links from live-v3 on restart. Keep exhausted downloads failed until an operator requests a retry. A submission without an advertised source has nothing to download. In either case, defer dependent analysis and preserve existing observations.

**Manual retry procedure for M7.1d**

1. Identify the failed contest and submission in the API logs. Resolve the reported cause, such as expired credentials. If the submission has no source reference, wait for the upstream adapter to supply one.
2. From a host with access to the internal listener, substitute the contest ID and URL-encoded submission ID. This example retries submission `101` in `practice`.

   ```sh
   base=http://127.0.0.1:8100/api/v1/contests/practice
   curl --fail-with-body -X POST "$base/submissions/101/files/retry"
   ```

3. Check the API logs for completion or renewed failure for that submission. The request starts a fresh bounded attempt cycle for exhausted downloads only. Repeating it while work is pending must not create parallel downloads or reset the budget. Successfully stored files remain untouched.

### Retention and recovery

Retain meaningful history indefinitely by default, including retired generation logs and tuning, feed events, edits, overrides, commentary revisions, analytical outcomes and their referenced inputs. Keeping only the latest scoreboard per generation, current checkpoints and latest heartbeat avoids collecting redundant operational history. Preserve interrupted jobs until resumed or explicitly discarded. Completed job metadata outlives redundant staging copies.

Make storage attributable to contests, generations, rules, sessions and jobs. A runaway rule can also fill shared feed tables. Generation-aware storage and partitioning of high-volume data where appropriate make targeted cleanup feasible. **No dedicated maintenance mode or cleanup CLI is required.** During exceptional downtime an operator or AI agent can use [the PostgreSQL recovery runbook](generation-recovery.md), with existing application code for replay and reconciliation. Retention does not replace backups.

## Deployment and updates

The standard installation is a single server running Docker Compose. Mount independently replaceable Gradle application distributions into stable runtime images. Include native Git in the Code Analyzer runtime. PostgreSQL is containerized by default, with an external instance possible through configuration. API and main Katalyzer form the core application. Compose profiles add Code Analyzer and expensive workers. Workers on other machines connect over HTTP. Keep native distributions runnable outside Docker.

Give each rehearsal and contest its own Compose project and host directory. Separate configuration, secrets, PostgreSQL data, team Git history, logs, web assets and application releases. Leave prior installations intact. Boot only the designated active installation. Expose listeners deliberately on authorized networks. Keep database access private and restrict privileged internal routes, including submission files, to their intended consumers.

### Packaging and delivery

The [release guide](../deploy/OPERATIONS.md) describes the `releaseBundle` and component tasks. An installer on the host verifies `SHA256SUMS` and the configuration checkout against `release.json`. Versioned service directories contain the component hash and input revisions. The `main` and `sources` services each have their own directory and symlinks even when they share a Katalyzer archive. Ktor sends `Cache-Control: no-cache` on iCAT navigation responses so returning tabs revalidate the entry point.

Gradle provisions pinned Node.js for the npm build with a committed lockfile. Backend-only tests need no frontend build. Frontend developers can run Vite with an API proxy. In production Ktor serves an external static directory under `/icat/` on the internal listener. Return the SPA entry point for frontend navigation only. Missing assets and unknown API routes retain their errors. Contest data comes from runtime API calls. No Node.js runtime or separate web server is required.

CI and local builds use the same tasks for individual archives and a complete bundle. Ship runtime images separately for offline installation. Include deployment tooling, example configuration, checksums and a manifest. Record full Git revisions of the application, live-v3 and applied contest configuration. Use release tags for official releases. Preserve deployed commits with Git references. Prepare and verify an offline build environment before a contest.

1. A small deployment script checks clean committed inputs, artifact identity, checksums and configuration before interruption. This includes a local live-v3 checkout when used. No push or CI round trip is required for a local contest fix.
2. Prepare a new versioned directory under `applications/<component>/`. Mount its parent read-only. Gracefully stop only the affected JVM process, switch `current` atomically, start it and verify the revision, health and progress. Preserve the previous distribution.
3. For iCAT, publish hashed assets before replacing the revalidated HTML entry point. Retain older assets for open tabs. No API restart is needed.
4. Rollback is explicit. Check schema, configuration and data compatibility first. Switching binaries cannot undo erroneous commentary or restore missing state. Use scoped recomputation or an operator-triggered rebuild where necessary.

## Monitoring and failure handling

The [operator guide](../deploy/OPERATIONS.md#monitor-a-running-site) lists checks, exit codes and restart settings. The internal `/status` response includes [operations](../api/src/test/resources/contracts/v1/operations.json) for the current contest and the installed API release when available. Only the active scoreboard contributes to these diagnostics. `lastUpdateAt` and `lastSuccessfulCheckAt` are observations in this process. `/workers` reports `heartbeatOverdue` using the database clock and the same timeout as activation. A late heartbeat does not transfer ownership or automatically change readiness after activation.

The shared shutdown budget is `shutdownGracePeriod` in `common.yaml` with an optional override in `api.yaml`. API failures use exit 3 for migrations and exit 4 for CLICS startup synchronization. Keep the API on manual restart. Keep the outer Compose stop deadline longer than the application budget.

Use structured JSON logs with rotation in production and readable local output in development. Include stable event names, timestamps, component and configuration revisions, contest, generation, sequence, worker session, rule and subject where relevant. Exclude credentials, hidden verdicts and privileged contents, including in upstream error diagnostics.

Expose liveness, readiness and progress independently through internal health and status resources. The API accepts worker connections before generation activation. A quiet contest is normal. iCAT displays status and a persistent connection warning even when the API cannot serve diagnostics.

Use `GET /health/live` and `GET /health/ready` at the root of the internal listener, outside the contest namespace. Return HTTP 200 when healthy and 503 when unavailable. Readiness requires both listeners, a working database connection and, for an ingested contest, source synchronization and an active generation. Worker registration must remain reachable during synchronization.

| Area | Useful evidence |
|---|---|
| Ingestion | Last observed update or successful poll, active and staged generations, timeout phase, REST check results, discrepancy age and buffered input |
| Analysis | Worker heartbeat, ownership, contiguous progress, lag, pending and failed work, scoreboard revision and unusual output growth by rule |
| Collection | Last successful capture by team, failures, latest Git commit, acknowledged batch and backlog |
| Storage and releases | Running revisions, database, artifact and repository growth, disk headroom and recent errors where observable |

Report only observable connection state. A recent update cannot prove that a transparent upstream connection is still healthy. Use logs and inspection of the host when the API is unavailable. There is no independent watchdog, Prometheus deployment, notification integration or automatic remediation in the initial design.

| Failure or operation | Policy |
|---|---|
| Temporary network or database interruption | Retry recoverable operations with backoff. Clients reconnect independently. Continue Git capture where possible. |
| Process exits | Configure per service. Default applications and finite jobs to `restart: "no"` and PostgreSQL to `unless-stopped`. Preserve distinct exit reasons for operators. |
| Synchronization timeout, invalid configuration or failed migration | Stop with diagnostics for immediate investigation. Never mask these failures with a restart loop. |
| Planned shutdown | Handle SIGTERM with a configurable grace period (initially 30 seconds). Finish or roll back writes, checkpoint only durable work and retain pending captures. Abrupt termination must remain recoverable. |

Automated backup and restore tooling is deferred. Keep PostgreSQL and Git accessible for independent backup. Without recoverable copies, losing the host can permanently lose notes, overrides, edit evidence and publication history. The [manual recovery runbook](generation-recovery.md) assumes the operator verifies available recovery sources before destructive work.

## Deployment scale and optional goals

The reference deployment runs on one server. A typical five-hour contest has about 150 teams, 12 problems and up to 10,000 submissions, with peaks around 100 submissions per minute. About 10 analysts and 10 observers use iCAT concurrently.

**Skip any of these four goals if meeting it adds complexity.** None is an acceptance criterion or a condition for activating a generation.

- **Resume live commentary within about five minutes.** With a healthy upstream, measure from the start of a full rebuild until required rules can deliver commentary for applicable live updates. Include upstream and worker replay, reconciliation, activation and catching up on updates received during the rebuild. Optional analysis can finish later.
- **Group writes where convenient.** When events or results already arrive together, ingest or submit them in groups to reduce HTTP and database round trips. Keep results independently idempotent and advance checkpoints only through contiguous, durable work.
- **Keep expensive analysis from delaying live rules.** Where practical on the same server, use optional workers for source analysis or AI tasks and limit the resources used by standalone recomputation jobs.
- **Make stalled recovery visible.** Use existing discrepancies, elapsed time and worker checkpoints to show when replay stops making progress even as unrelated updates arrive. This leaves the [CLICS inactivity timeout](#clics-replay-compatibility) unchanged.

## Compatibility and design limits

Internal compatibility covers a single contest. Keep deployed clients, event readers, migrations and configurations usable across contest-day patches, coordinating upgrades when a breaking change is unavoidable. Between contests, internal formats may change and layouts may reset. Reopen old installations with their matching revisions. Preserve the external CLICS contract across contests.

The [contest replay test](https://github.com/icpc-live/autoanalyst/blob/7753fa6bfd858347cfae1ab0eec5e70361635983/tests/e2e/README.md) documents observable behavior at the [PR #68 baseline](https://github.com/icpc-live/autoanalyst/pull/68). Its MySQL, PHP and table assertions describe the existing application. The durable requirements are correct first-solve commentary, WA/AC history, rankings and penalties, team and problem navigation, visible editing activity, and an analyst note reaching both the live stream and commentary reads. In the fixture, South leads after solving A at minute 7. North solves at minute 12 with a 20-minute penalty.

The [existing scoreboard client](https://github.com/icpc-live/autoanalyst/blob/7753fa6bfd858347cfae1ab0eec5e70361635983/katalyze/src/main/resources/web/scores.js) uses `/icat/api/scoreboard` and `/icat/api/teams` through [Apache](https://github.com/icpc-live/autoanalyst/blob/7753fa6bfd858347cfae1ab0eec5e70361635983/apache.conf). The v3 iCAT standings panel replaces that client. It reads `GET /api/v1/contests/{contestId}/scoreboard` and team metadata from the analysis feed. Independent consumers can use the matching `/teams` resource. Remove the old Apache aliases on migration. The optional `/edit_activity/{id}` estimate is retired. Use `/timeline?teamId=…` for observed edits. An estimate of time spent editing requires a separate consumer decision. The public commentary contract remains fixed regardless of the upstream source.

The following details remain open. They do not change the ownership or consistency decisions above.

- Exact internal wire schemas, endpoint names, ports, compatibility routing and error responses.
- Completion policies for other incremental adapters, and how long a live REST discrepancy must persist before escalation.
- Per-rule defaults for historical recomputation after version changes, and revision semantics for re-extracting observations from an existing batch.
- Exact physical partitioning, deployment-specific emergency SQL and recovery of a damaged shared feed if a full replay baseline cannot be preserved.

The design does not require per-rule state snapshots, partitioning a single live rule across workers, runtime delivery of recomputation commands, an editorial approval workflow, a general historical “as of” query engine or a second storage backend.
