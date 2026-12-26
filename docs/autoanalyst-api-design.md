# AutoAnalyst v3 API design

**Status** — Agreed architecture for the redesign. This document describes target behavior. The [current application](https://github.com/icpc-live/autoanalyst/blob/7753fa6bfd858347cfae1ab0eec5e70361635983/katalyze/src/main/kotlin/katalyzeapp/KatalyzerV2.kt) still uses MySQL and runs ingestion, analysis, and HTTP serving together. Endpoint spellings, ports, serialized examples, and configuration keys below illustrate the contracts unless identified as existing interfaces.

AutoAnalyst ingests each contest once and owns its durable history. Katalyzer computes standings and commentary from a replayable contest stream. Code Analyzer observes editing activity and estimates which problems teams are working on. iCAT presents their combined results and lets analysts contribute notes and corrections.

The central recovery guarantee is that **rebuilding a contest can change our understanding of its history without announcing the same news twice**. A first solve missed during an outage must still reach the commentary feed if the evidence supports it. An apparent first solve caused solely by replay order must never reach it.

**Rewrite boundary.** AutoAnalyst v3 is a complete rewrite. The future implementation branch is `autoanalyst-v3`. Its first commit removes the existing code. The current repository remains a behavioral reference through Git history. Kotlin is preferred wherever useful, including for functionality currently in PHP or Python. The names iCAT, Code Analyzer and Katalyzer identify responsibilities in this design. They impose no requirement to retain the current languages, source trees or database schema.

## Contents

- [System boundaries](#system-boundaries)
- [Contest ingestion and visibility](#contest-ingestion-and-visibility)
- [Generations and recovery](#generations-and-recovery)
- [Worker protocol](#worker-protocol)
- [Analysis and commentary](#analysis-and-commentary)
- [Historical recomputation](#historical-recomputation)
- [Scoreboard](#scoreboard)
- [Code Analyzer and file mappings](#code-analyzer-and-file-mappings)
- [Activity and timeline](#activity-and-timeline)
- [Feed persistence and synchronization](#feed-persistence-and-synchronization)
- [PostgreSQL and artifacts](#postgresql-and-artifacts)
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
| `/state`, `/teams`, `/problems`, `/submissions`, `/judgements` | Read effective contest data, including original judgement details where available |
| `/submissions/{id}/files` | Retrieve available source archives or file representations for analysis |
| `/generations`, `/generations/{g}`, `/workers` | Discover active and staged generations, source synchronization, ownership, checkpoints and lag |
| `/generations/{g}/analysis`, `/generations/{g}/scoreboard`, `/generations/{g}/workers/{workerId}/checkpoint` | Write independently retryable results and progress within one generation |
| `/scoreboard`, `/commentary`, `/commentary/{id}/history` | Read visible results and revisions, submit or correct analyst notes |
| `/recomputation-jobs`, `/recomputation-jobs/{id}/results` | Track finite jobs and stage their outcomes separately from live results |
| `/edit-batches`, `/files`, `/edits`, `/activity`, `/timeline` | Submit observations, manage inference and overrides, query activity and history |

Internal resources must remain off the external commentary interface. Application-level authentication and role management are deferred. Deployments must isolate internal access and keep privileged source files and server configuration out of browser bootstrap data and public feeds.

### Representations and identifiers

Use `live-v3` as the common **computational model**. Native adapters produce contest information, run updates and optional upstream commentary. Workers convert the stream back into the types used by [RuleInterface](https://github.com/icpc-live/autoanalyst/blob/7753fa6bfd858347cfae1ab0eec5e70361635983/katalyze/src/main/kotlin/rules_kt/RuleInterface.kt). AutoAnalyst owns versioned representations for HTTP, event logs, snapshots and persisted analytical outcomes. Replaying retained data requires a reader or conversion for its recorded schema version. A library upgrade alone must never change the interpretation of a stored object.

Resource IDs are opaque strings scoped to a contest. Keep upstream IDs distinct from display labels. Problem `bridges` may have label `A`. The [existing commentary reference conversion](https://github.com/icpc-live/autoanalyst/blob/7753fa6bfd858347cfae1ab0eec5e70361635983/katalyze/src/main/kotlin/katalyzeapp/CommentaryEntityReferences.kt) illustrates the boundary between iCAT's `#t2` / `#pA` and CLICS `{team:2}` / `{problem:bridges}`. Use stable IDs internally and resolve labels using the applicable contest metadata.

## Contest ingestion and visibility

A contest can run entirely through a native `live-v3` CDS plugin. The common model must work without CLICS endpoints, original judgement objects, source files or upstream resume tokens. Adapters declare the data and synchronization mechanisms they support. A worker can skip a rule whose prerequisites are unavailable. Missing inputs for an individual observation must remain distinguishable from a completed negative analysis.

| Input | Evidence that the initial load is ready |
|---|---|
| CLICS HTTP | Compatibility with a fixed REST target as described below |
| Full-reload plugin, such as PCMS or Codeforces in the pinned library | First successful complete load processed, preserving the load boundary before flattening updates |
| Finite local NDJSON | End of input |
| Other incremental plugin | An explicit adapter-specific completion policy |

A full-reload plugin compares subsequent polls with existing state and emits changes within the same generation. A failed poll is retried. A new generation is unnecessary for each poll.

### Tuning and freeze

The API applies the ordered contest-wide tuning rules before distributing contest state. Preserve the original, visibility-safe contest metadata alongside the effective representation. Each generation records one immutable tuning configuration and its hash. **Every tuning change creates a new generation**, even for a display-only change. Compare configuration on startup. Analytical rule settings, analyzer heuristics and manual mappings have their own lifecycles.

Upstream visibility is the first line of protection. The API also enforces the effective freeze at ingestion, using **submission contest time**. A submission made before the boundary can receive a public verdict during the freeze. A submission at or after the boundary stays pending while frozen. Discard hidden verdicts, including those embedded in run updates, before persistence, logging, analysis or distribution. Do not expose a verdict until its submission time and visibility are known. Reconcile on thaw because an upstream system may never resend a discarded verdict.

Apply the same visibility policy to synchronization targets. Compare upstream objects before presentation or scoring overrides so a tuned name or penalty cannot prevent synchronization. A previous generation must never expose data newly hidden by a stricter visibility policy. Withhold affected reads if a safe fallback is unavailable.

## Generations and recovery

A **generation** is one reconstruction of a contest under a fixed tuning configuration. At most one generation is active for a contest. Consumers use the active generation by default. Workers explicitly select the generation whose input and analysis they are processing. Candidate standings and analytical writes stay private until activation.

| Situation | Behavior |
|---|---|
| Ordinary API restart | Restore committed state and upstream cursor, resume where supported and reconcile duplicates or uncertainty. Preserve durable feed positions. |
| Upstream restart or inconsistent replay | Stage a replacement when the active state cannot be safely reconciled. Avoid applying historical intermediate states to readers. |
| Forced startup rebuild, e.g. `--rebuild-contest` | Reconstruct from the configured source even when stored contest state is wrong. Previous counts and IDs are diagnostic only. |
| Worker restart | Restore that worker from the existing generation log. |
| Rule fix or inference change | Recompute the affected analysis independently of contest ingestion. |

During a rebuild, readers continue to see the last known good state where possible. Standings may be stale. Expose synchronization status. Analysts can still write notes and Code Analyzer can submit observations. These records, manual overrides and external commentary history belong to the contest and survive generation changes. At first startup there is no fallback state.

### CLICS replay compatibility

The [CLICS 2023-06 event feed](https://ccs-specs.icpc.io/2023-06/contest_api#event-feed) permits duplicate, reordered and coalesced updates. A `since_token` request can return extra events or HTTP 400. Upstream tokens belong to ingestion alone. The standard has no general marker for the end of an ongoing contest's replay prefix.

1. Connect to the event feed and build staged state. Fetch a fixed target from the required REST resources, including contest state, teams, problems, submissions and judgements. Include updates processed while those requests were in flight.
2. Compare resource IDs and normalized contents. A demonstrably later state can satisfy a target, for example the same pending judgement completing. A later judging timestamp alone does not establish a newer revision. Additional objects are allowed.
3. Require compatibility **simultaneously** across the target, with mandatory references resolved. Reopen a discrepancy if a later update invalidates an earlier match. Neither counts nor a missing object in partial replay establish completeness or deletion.
4. Once the target exists, start the configurable inactivity timer (default `10s`). Reset it on a change to reconstructed state. Ignore duplicate no-ops and keepalives. If still incompatible after the interval, log the outstanding IDs and safe differences, leave the candidate inactive and **terminate the API process with an error**. The timer does not apply to normal live operation or full-reload polling.

Compatibility is an operating assumption about supported sources. CLICS gives no such guarantee. Separate REST responses can describe different moments. A replay might never contain some observed intermediate state, or might briefly match and later diverge. Silence never proves success. Unrelated changes can postpone the timeout indefinitely, so expose the outstanding discrepancies and elapsed time. This policy has no automatic REST retargeting or operator approval step.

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

Activation requires accepted results and contiguous checkpoints through `B` from all required workers, an authoritative scoreboard at `B` and reconciliation of the covered rule scopes. Optional workers may lag. Preserve unverified results outside completed scopes. If synchronization evidence becomes unreliable, revalidate or abandon the candidate. A failed required worker blocks activation.

Commit the new active generation, corresponding visible state and feed changes atomically. Reconcile against the latest contest-wide notes and history, including writes during rebuilding. Retire the old generation, reject its stale writes and drain buffered updates in order. A failure before commit leaves the old generation active. A restart after commit recovers the new one. Never announce every intermediate candidate change.

## Worker protocol

AutoAnalyst configures a static set of required worker IDs, for example `main`. Each Katalyzer process dynamically registers its stable worker ID, scoreboard responsibility, rule IDs, algorithm versions and effective configuration hashes. Status exposes the current session, owned rules, generation, latest heartbeat, committed checkpoint and lag. A worker's liveness alone is insufficient evidence of completed analysis.

**Exclusive ownership** applies to each `(contestId, ruleId)`, including the authoritative scoreboard role. Overlapping live registrations conflict. A new version does not create a new ownership namespace. A process receives a session ID. On explicit transfer or replacement the API invalidates the previous session. Every result and checkpoint write verifies ownership, session, generation and input freshness. A disconnected process cannot revive its authority by sending a late write. Session checks coordinate writers and do not authenticate callers.

### Input and replay

The API broadcasts the same contest log to independent consumers. Each generation has its own NDJSON stream and a fresh Katalyzer pipeline. A connection never switches to another generation. Illustrative frames for `GET /generations/18/event-feed?after=8540` follow. Update payloads are abbreviated.

```jsonl
{"type":"update","sequence":8541,"data":{"type":"run","id":"102","result":"pending"}}
{"type":"update","sequence":8542,"data":{"type":"run","id":"102","result":"AC"}}
{"type":"sync-complete","throughSequence":8542}
```

The marker means the producer has reached the specified boundary. It does not mean the worker has processed or committed it. A consumer can discover an aborted generation and stop the corresponding pipeline. Live processing applies computed data and standings calculations after decoding the already tuned updates.

On restart, **replay from the beginning** to restore in-memory state. For unchanged rules suppress already committed writes through the checkpoint. Reuse compatible expensive outcomes where possible. Then process the remaining events normally. A checkpoint alone cannot initialize a stateful rule. The protocol allows a versioned contest snapshot with its exact generation and sequence followed by incremental events. Such a snapshot is sufficient only when the consumer can reconstruct all required state from it.

### Output and progress

Results are independent idempotent writes. An explicit checkpoint records the highest **contiguous** sequence durably handled by a worker in a generation. A worker can prioritize or parallelize suitable analyses, even if it must consume input in order to build context.

| Operation | Contract |
|---|---|
| Write outcomes, commentary candidates or a scoreboard | Retry safely under stable identities. Reject stale inputs, revisions or sessions. |
| Advance checkpoint | Advance monotonically after every required result through the position is durable. An event can require no output. |
| Retry after a crash | Reconstruct state and repeat or reuse unfinished work. A lost acknowledgement cannot duplicate a message or advance a checkpoint prematurely. |

For example, if sequences 103 and 104 finish before 100–102, their results may be stored immediately. The checkpoint stays at 99 until the gap closes. Live writes from a single event can become visible at different times. Staged writes remain private. Workers never need a shared task queue to receive the same input.

## Analysis and commentary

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

- A rank prediction made while a submission was pending can remain a correct historical observation after a WA. A replay containing only the WA cannot reconstruct the original prediction. Use retained history where available.
- For `SmallFixAfterAccepted`, reuse requires the same accepted submission, relevant preceding incorrect attempt, verdicts, source contents and compatible algorithm and settings. Check that the preceding attempt is still the correct one. An unchanged source URL alone proves nothing. Missing files defer evaluation. A completed analysis finding a large diff is a valuable negative result.
- A team genuinely led before a rejudgement. Keep the observed transition. A temporary lead created solely by out-of-order reconstruction must not escape staging.

### External feed and corrections

Preserve these existing read-only paths with their literal contest segment.

```http
GET /api/contests/contest/event-feed
GET /api/contests/contest/commentary
GET /api/contests/contest/commentary/{id}
```

The external feed carries only CLICS commentary events in NDJSON. The collection and item endpoints expose current external representations. Never send internal controls, raw contest updates, source references or staging results there.

`enteredFeedAt` is nullable until the first transaction committing the commentary to that feed. Preserve it across edits, retractions, restorations and rebuilds. It records no individual client's receipt. Eligible visible messages enter automatically without an editorial approval workflow. A revised external object retains its ID and submission references and receives a fresh event token. A separate newsworthy correction has its own identity.

**Retract by updating the original message under the same ID.** Retain the original wording internally. Use explicit correction text even if the external representation also carries tags. The pinned live-v3 [CLICS handler](https://github.com/icpc/live-v3/blob/7ecd7152ef/src/cds/plugins/clics/src/main/kotlin/org/icpclive/cds/plugins/clics/ClicsModel.kt#L338-L345) removes a deleted object before a [required lookup](https://github.com/icpc/live-v3/blob/7ecd7152ef/src/cds/plugins/clics/src/main/kotlin/org/icpclive/cds/plugins/clics/ClicsModel.kt#L68-L73). A [later revision](https://github.com/icpc/live-v3/blob/fa479186e1f7308df26668319b12ba505f26771d/src/cds/plugins/clics/src/main/kotlin/org/icpclive/cds/plugins/clics/ClicsModel.kt#L69-L71) silently skips the deletion notification. The [analytics service](https://github.com/icpc/live-v3/blob/fa479186e1f7308df26668319b12ba505f26771d/src/backend/src/main/kotlin/org/icpclive/service/AnalyticsService.kt#L234-L235) can replace a comment by ID. Already displayed broadcast text cannot be recalled reliably.

**Example.** South's submission 102 solves A first. Its commentary has ID 501 and key `submission:102`. During an outage the verdict changes to WA and North's submission 103 becomes the first solve. At activation, update 501 to say South no longer holds the first solve. Create the North message under `submission:103` if absent. Replaying the same history again emits neither change. If a rule bug caused the error, the wording must not imply a rejudgement.

## Historical recomputation

A standalone Katalyzer CLI job runs finite replay without subscribing to live updates. YAML selects rules and optional time, team and problem scopes. The command shape is `katalyzer recompute --config recompute.yaml`. This example is illustrative.

```yaml
autoAnalyst:
  contestId: wf2026
recomputation:
  from: "2:00:00"
  to: "4:00:00"
  teams: ["42", "53"]
  problems: ["bridges"]
  dryRun: true
rules:
  - SmallFixAfterAccepted
```

1. Register a temporary job with a fixed generation, upper input sequence, scope, rule versions and configuration. Omitted filters cover the available history up to that boundary. A job has scoped staging authority only. It cannot assume live ownership, advance the live checkpoint or gate activation.
2. Replay the necessary earlier history through the fixed boundary, then close the stream. Scope determines **which outcomes can change**. A solve at 02:05 may require the WA at 01:55 even when the interval starts at 02:00. Use half-open intervals and reject filters a rule cannot evaluate correctly.
3. Stage outcomes, including successful negative ones. Record progress and input identities independently of live processing. An interrupted job can reuse compatible staged work. A dry run reports proposed changes without applying them.
4. Only a successfully finished job may apply results. Recheck the generation, rule authority, input versions and intervening live changes. Preserve newer or conflicting outcomes for reevaluation. Reconcile only successfully covered subjects. An interruption during application must not leave half the job visible.

A rule version or configuration change makes prior reuse a decision about compatibility. It does not itself invalidate or retract every observation. The CLI supports deliberate reanalysis without rebuilding a contest. The default automatic versus operator-triggered policy per rule remains open.

## Scoreboard

One authoritative worker computes standings using `live-v3` and submits **complete, compressed, versioned AutoAnalyst snapshots**. Include generation, highest incorporated input sequence, scoreboard revision, contest time, generation timestamp, ordered team IDs and ranks, scores, penalties, per-problem results, pending counts, and potential ranks and time margins where applicable. Preserve scoring-system distinctions and explicit units. The API owns team and media metadata independently of the scoreboard worker.

Replace the latest snapshot per generation atomically. Accept identical retries and reject regressions in input position, stale revisions or stale sessions. A revision can advance without a new input sequence because hypothetical solve times change. The latest snapshot is enough for ordinary reads. A feed invalidation refers to a revision, without storing every scoreboard in the feed.

- After an idle period, refresh immediately on a relevant change. Coalesce bursts with a default minimum of **2 wall-clock seconds** between updates.
- Schedule a time-based refresh every **contest minute** while the clock advances. Coalesce ticks during accelerated replay. Once the clock stops, judgements, rejudgements and other changes still trigger updates.
- Keep one calculation in flight, based on consistent immutable state. Schedule a follow-up if changes arrive meanwhile. Keep ingestion and rule processing independent.
- Suppress intermediate snapshot submissions during replay. Produce a complete snapshot at the activation boundary even if rate limiting would delay it.

## Code Analyzer and file mappings

Team backup collection and Git remain separate from contest ingestion. The analyzer detects language, file modifications, editor autosaves and line changes. A useful observation may have no Git diff. Persist raw observations independently of problem attribution and contest generation.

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

Count distinct editing teams in a bucket independently from edits and changed lines. The legacy [activity query](https://github.com/icpc-live/autoanalyst/blob/7753fa6bfd858347cfae1ab0eec5e70361635983/www/activity_data_source.php#L42-L56) counts teams even though [CodeActivity.php](https://github.com/icpc-live/autoanalyst/blob/7753fa6bfd858347cfae1ab0eec5e70361635983/www/api/CodeActivity.php) calls the result `num_edited_lines`. Do not infer development time from gaps between edits as a general metric. Preserve legacy estimates only for compatibility where required.

### Historical interpretation

`contestTime` locates an observation in contest history. `recordedAt` records when AutoAnalyst learned it. A feed sequence orders committed changes, even when timestamps tie. `enteredFeedAt` has the narrower external commentary meaning defined above.

The timeline uses contest time with a stable tie-breaker. If an inference recorded at 01:00 identifies the file edited at 00:15, the corrected attribution appears at 00:15. Clients discover the change through a new analysis feed event. A historical time cursor alone cannot discover such a correction.

- Show the current interpretation of each observation. Keep identities and accessible revision history, including human edits and mapping changes.
- Preserve actual submission and judgement transitions, including observed rejudgements. A real AC followed by WA is distinct from an erroneous analytical claim.
- Show verified and explicitly marked unverified commentary. Hide retracted commentary by default and allow `includeRetracted=true`. Show the latest corrected version with revision metadata. Internal operational events do not belong in the ordinary timeline.
- Individual history is available by identity. Arbitrary reconstruction of the entire timeline as known at a previous wall-clock time or feed sequence is outside this contract.

## Feed persistence and synchronization

All three feeds are durable. Persist a visible resource change and its corresponding feed records in the same transaction. Sequences reflect commit order within each feed. A database-generated ID alone cannot provide this invariant. If 102 commits before an in-flight 101, advancing a cursor to 102 could skip 101 permanently. Serialize position allocation through commit per feed, for example with a transactional counter row. Treat upstream tokens, worker positions, scoreboard revisions, external tokens and analysis feed positions as different values.

### Analysis feed payloads

Use one policy per resource type. Consumers receive only changes to visible state. Private staged results and dry runs must never reach ordinary subscribers.

| Event kind | Examples | Client action |
|---|---|---|
| Complete resource | Team, problem, submission with verdict, commentary revision, edit or edit batch, file mapping | Replace by ID or apply the batch idempotently |
| Invalidation or reference | Scoreboard revision, affected team/problem/time ranges, large analysis artifact | Mark affected resources stale and retrieve current representations as needed |
| Lifecycle | Generation activated, worker status changed | Update status and refresh affected resources |

Include sufficient scope to invalidate previously displayed data. A generation change must replace or invalidate all affected cached collections, including objects absent from the replacement. No raw submission files are embedded. A notification about a derived view does not guarantee that an old revision of the view remains retrievable.

### Connecting and reconnecting

Initial synchronization and reconnection use the same NDJSON procedure. Use `GET /analysis-feed` from sequence zero for a new client or `GET /analysis-feed?after=18422` for a client retaining the corresponding applied state.

1. Capture the current committed upper sequence. Replay through it in order. Continue retaining concurrent commits.
2. Emit a connection-specific `sync-complete` marker with that boundary. This marker is independent of the one used for worker activation and consumes no persistent event position.
3. Continue with later events without gaps. Delivery is at least once. Deduplicate by position, apply replacements idempotently and advance the local cursor only with successfully applied state, including outstanding invalidations.
4. Use the same state handlers during replay and live operation. Suppress historical notification sounds and pop-ups. Coalesce repeated invalidations and fetch each needed current resource after synchronization. Recheck revisions to prevent a delayed fetch from overwriting a more recent update.

```jsonl
{"sequence":18423,"type":"scoreboard","operation":"invalidate","revision":127}
{"sequence":18424,"type":"activity","operation":"invalidate","teamIds":["42"],"problemIds":["apples","bridges"],"from":"0:35:00"}
{"type":"sync-complete","throughSequence":18424}
{"sequence":18425,"type":"generation-activated","previousGeneration":17,"generation":18}
```

The cursor remains valid across ordinary API restarts and generation replacements. A client that loses its local state must replay from zero. Retain the complete log by default. Never silently skip missing history. The [recovery runbook](generation-recovery.md#5-protect-feed-continuity) covers exceptional loss of feed continuity.

External commentary tokens have their own durable ordering. A valid `since_token` resumes the CLICS feed with at least the changes since that token. Reject an unusable token with HTTP 400. Reconnecting external clients can see an event more than once. A retry of an unchanged analytical result must never create an additional external event.

## PostgreSQL and artifacts

PostgreSQL is the sole database. Use transactional storage, explicit relationships, scoped uniqueness and a traceable origin for every write. Stable identifiers and references must survive a change of generation.

| Scope | Retained state |
|---|---|
| Contest | Analyst notes, logical commentary identities and revisions, external events, analysis feed, edits, file decisions, source references, rule ownership and job history |
| Generation | Tuned input history, visibility-safe original metadata, configuration revision, upstream cursor, current state, latest scoreboard and worker checkpoints |
| Rule evaluation or job | Subject, dependencies, input boundary, rule version and settings, session or job ID, staged outputs and accepted outcome history |
| Artifact | Immutable bytes, content hash, size and media type, referenced by contest-scoped records |

Keep frequently queried IDs and times in relational columns. Versioned event payloads and variable analytical evidence fit `JSONB`. PostgreSQL [range constraints](https://www.postgresql.org/docs/current/rangetypes.html#RANGETYPES-CONSTRAINT) can prevent overlaps within each current mapping layer. [Partial unique indexes](https://www.postgresql.org/docs/current/indexes-partial.html) can enforce one active generation, one live rule owner and one current revision in their respective scopes. Physical schema and partition choices remain separate from these invariants.

### Binary storage

Use a pluggable artifact interface with PostgreSQL `BYTEA` as the sole initial backend. Preserve original submission archives, entry boundaries, names and bytes. Keep artifact references and ordinary metadata separate from reads of binary contents. Deduplicate immutable content by SHA-256. Distinguish an archive digest from file-content digests so compression changes alone need not trigger source reanalysis.

Code Analyzer retains backup history in Git. Keep repository, commit and path references with the relevant observations. Preserve Git repositories independently of PostgreSQL backups. Small structured results can live in PostgreSQL alongside references to large artifacts. Additional storage backends and AI processing are optional.

### Retention and recovery

Retain meaningful history indefinitely by default, including retired generation logs and tuning, feed events, edits, overrides, commentary revisions, analytical outcomes and their referenced inputs. Keeping only the latest scoreboard per generation, current checkpoints and latest heartbeat avoids collecting redundant operational history. Preserve interrupted jobs until resumed or explicitly discarded. Completed job metadata outlives redundant staging copies.

Make storage attributable to contests, generations, rules, sessions and jobs. A runaway rule can also fill shared feed tables. Generation-aware storage and partitioning of high-volume data where appropriate make targeted cleanup feasible. **No dedicated maintenance mode or cleanup CLI is required.** During exceptional downtime an operator or AI agent can use [the PostgreSQL recovery runbook](generation-recovery.md), with existing application code for replay and reconciliation. Retention does not replace backups.

## Deployment scale and optional goals

The reference deployment runs on one server. A typical five-hour contest has about 150 teams, 12 problems and up to 10,000 submissions, with peaks around 100 submissions per minute. About 10 analysts and 10 observers use iCAT concurrently.

**Skip any of these four goals if meeting it adds complexity.** None is an acceptance criterion or a condition for activating a generation.

- **Resume live commentary within about five minutes.** With a healthy upstream, measure from the start of a full rebuild until required rules can deliver commentary for applicable live updates. Include upstream and worker replay, reconciliation, activation and catching up on updates received during the rebuild. Optional analysis can finish later.
- **Group writes where convenient.** When events or results already arrive together, ingest or submit them in groups to reduce HTTP and database round trips. Keep results independently idempotent and advance checkpoints only through contiguous, durable work.
- **Keep expensive analysis from delaying live rules.** Where practical on the same server, use optional workers for source analysis or AI tasks and limit the resources used by standalone recomputation jobs.
- **Make stalled recovery visible.** Use existing discrepancies, elapsed time and worker checkpoints to show when replay stops making progress even as unrelated updates arrive. This leaves the [CLICS inactivity timeout](#clics-replay-compatibility) unchanged.

## Compatibility and design limits

The [contest replay test](https://github.com/icpc-live/autoanalyst/blob/7753fa6bfd858347cfae1ab0eec5e70361635983/tests/e2e/README.md) documents observable behavior at the [PR #68 baseline](https://github.com/icpc-live/autoanalyst/pull/68). Its MySQL, PHP and table assertions describe the existing application. The durable requirements are correct first-solve commentary, WA/AC history, rankings and penalties, team and problem navigation, visible editing activity, and an analyst note reaching both the live stream and commentary reads. In the fixture, South leads after solving A at minute 7. North solves at minute 12 with a 20-minute penalty.

The [existing scoreboard client](https://github.com/icpc-live/autoanalyst/blob/7753fa6bfd858347cfae1ab0eec5e70361635983/katalyze/src/main/resources/web/scores.js) uses `/icat/api/scoreboard` and `/icat/api/teams` through [Apache](https://github.com/icpc-live/autoanalyst/blob/7753fa6bfd858347cfae1ab0eec5e70361635983/apache.conf). Preserve these consumers through compatibility responses or an explicit client change. Account for the optional `/edit_activity/{id}` caller and its legacy estimate separately. The public commentary contract remains fixed regardless of the upstream source.

The following details remain open. They do not change the ownership or consistency decisions above.

- Exact internal wire schemas, endpoint names, ports, compatibility routing and error responses.
- Completion policies for incremental adapters without a reliable boundary, and any policy beyond the specified CLICS inactivity timeout.
- Per-rule defaults for historical recomputation after version changes, and revision semantics for re-extracting observations from an existing batch.
- Exact physical partitioning, deployment-specific emergency SQL and recovery of a damaged shared feed if a full replay baseline cannot be preserved.

The design does not require per-rule state snapshots, partitioning a single live rule across workers, runtime delivery of recomputation commands, an editorial approval workflow, a general historical “as of” query engine or a second storage backend.
