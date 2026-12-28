# AutoAnalyst v3 implementation plan

The [design](autoanalyst-api-design.md) defines the system. This checklist tracks the rewrite in delivery order. Follow [AGENTS.md](../AGENTS.md) for repository conventions.

Work directly on `autoanalyst-v3`. Keep `master` usable for legacy contests until v3 works. Take one small, independently verifiable step at a time. Mark a task complete with its implementation and tests. Record the command and outcome at the end of each milestone. Keep unfinished behavior visible in this file. Resolve [open details](autoanalyst-api-design.md#compatibility-and-design-limits) in the first task that needs them and update the design there.

The first runnable target is a local replay driving real standings (M2). M3 makes the system useful to a broadcast consumer. M4 verifies recovery before adding more clients. M5 restores the analyst workflow. M6 and M7 complete contest operations.

## M0 — Start the rewrite and establish the build

- [x] **M0.1** Start `autoanalyst-v3` from the committed design work. Remove the legacy implementation in isolation, retaining the license, v3 documents and agent guidance. Add the [README](../README.md) and [reference contest](../tests/e2e/contest.ndjson) in the next commit.
  - Verified that `git ls-tree -r --name-only d9983b3` lists only the five retained files. Compared the fixture byte for byte with `7753fa6`, parsed all 17 events and checked the first solve and final penalties of 7 and 32 minutes.
- [x] **M0.2** Add the root Gradle wrapper, JDK 21 toolchain, Kotlin conventions and pinned dependencies. Create [component modules](autoanalyst-api-design.md#modules-and-api-contracts) as their first functionality lands.
  - Verified `./gradlew clean build --warning-mode=fail` on JDK 21. In a disposable copy, a Kotlin module compiled to Java 21 bytecode and ran a Kotlin test on JUnit Platform. A non-JVM module stayed independent.
- [x] **M0.3** Start the API with separate internal and external Ktor listeners. Implement typed common and API configuration, relative paths, mounted secrets, `validate-config`, structured logs, health endpoints and graceful termination. Add [sanitized examples](../examples/config).
  - Verified `./gradlew --offline --warning-mode=fail clean build` on JDK 21. Eight tests cover configuration, secret handling, CLI exit codes, listener isolation, bind failure and SIGTERM. The [packaged CLI](../README.md#run-the-api) also validated the example directory. Database connectivity follows in M0.4.
- [x] **M0.4** Set up Jdbi over JDBC and HikariCP. Initialize an empty PostgreSQL database from `schema.sql` and establish its Flyway baseline. Exercise repeat startup, rollback and failure on invalid history. Use a pinned Zonky embedded PostgreSQL distribution, sharing a server and cloning a template database per integration test. Verify Linux x86-64 and Apple Silicon development support.
  - Verified `./gradlew --offline --warning-mode=fail clean build` on Apple Silicon with five unit tests and eleven integration tests. The six `DatabaseTest` cases also passed on an emulated Debian x86-64 guest using JRE 21 and the Linux PostgreSQL 18.7 binary. The packaged API retained committed data after restart, rejected a changed schema checksum before binding either listener and recovered readiness after a database outage.
- [x] **M0.5** Introduce the first versioned resource, Kotlin client, serialization fixture, generated OpenAPI document and local Swagger UI. Start the [build checks](#build-and-ci) with the working tasks.
  - Verified [contest status](../README.md#internal-api) with the CIO client and both JSON fixtures. Used Swagger UI in headless Chrome to execute the request with off-host requests blocked. Checked the push workflow with actionlint.

**M0 verification.** Run `./gradlew --offline --warning-mode=fail build` from a clean checkout with dependencies cached. The 19 tests cover repeat startup with a disposable database, data retention, configuration errors without secret values and external listener isolation for status, OpenAPI and Swagger UI.

## M1 — Ingest and replay a contest

- [x] **M1.1** Pin live-v3 and support a local composite build. Load native CDS settings and ordered tuning files. Test source discovery from a packaged application. Round-trip normalized contest metadata and run updates through the adapter, including opaque IDs, labels, units and missing optional data.
  - Verified all 27 tests on JDK 21 with `./gradlew --offline --warning-mode=fail clean build` and `./gradlew --offline -PliveV3Path=/path/to/live-v3 clean build` at `4db3b0c158`. The packaged API discovered CLICS, Codeforces and PCMS offline. The native CLICS test replayed [the reference contest](../tests/e2e/contest.ndjson) and checked the final metadata and all three results. The [adapter tests](../live-v3-adapter/src/test) cover versioned JSON, phases, ICPC and IOI scoring and omission of private media.
- [x] **M1.2** Ingest finite NDJSON first. Persist a private generation, effective submission state, observed transitions and its ordered log transactionally. Expose generation discovery and the replayable worker stream. Keep activation for M2.
  - Verified 32 tests on JDK 21 with the pinned dependencies and local composite build. [Packaged replay](../README.md#replay-a-staged-generation) yielded five updates and a boundary at sequence 5 from the 17-event fixture. Checked full replay, resume, identical restart, changed input, malformed input, premature EOF and listener isolation. [PostgreSQL tests](../api/src/test/kotlin/org/icpclive/autoanalyst/api/GenerationStoreTest.kt) cover pending → AC → WA, duplicate suppression, frozen verdict exclusion, concurrent import, rollback across batches and missing history. Activation and explicit thaw reconciliation remain open.
- [x] **M1.3** Apply tuning and enforce [freeze visibility](autoanalyst-api-design.md#tuning-and-freeze) before any durable write. Test submissions immediately before, at and after freeze, a delayed verdict, missing timestamps and thaw without a resent verdict.
  - Verified ordered native rules, immutable tuning identity, preservation of original metadata and suppression of frozen results and test times in PostgreSQL. The local replay rejects missing submission contest times. An explicit thaw triggers a fresh read even when the judgement appears only once.
- [x] **M1.4** Add a controllable local CLICS server. Implement the fixed REST target, simultaneous compatibility comparison, both startup timers and periodic live diagnostics. Distinguish failed requests, unchanged updates and actual mismatches.
  - Verified the packaged API with a [loopback CLICS fixture](../api/src/test/kotlin/org/icpclive/autoanalyst/api/ClicsFixture.kt). A previously matched WA changed to AC during startup and blocked staging until restored. Both timeouts exited nonzero. Tested HTTP thaw, a failed periodic request, persistent differences and recovery in the same generation.
- [x] **M1.5** Exercise a native full-reload CDS plugin against a local fixture. Preserve the successful load boundary and diff subsequent polls. Fail clearly for unsupported incremental sources.
  - Verified the native [PCMS fixture](../tests/e2e/pcms.xml) in the packaged API. Removing the XML file preserved the committed generation and restoring it with a changed verdict appended one update. Controlled polls covered initial failure, invalid snapshots, reordering, removal and restoration. A test incremental source failed before subscription.

**M1 verification.** Ran the 43-test build with the pinned dependencies and the local composite checkout. Compared the visible scoring inputs reconstructed from the worker logs of finite NDJSON, loopback HTTP CLICS and native PCMS. The same teams, problem IDs and labels, contest length, freeze offset, penalty setting, submissions, times and results survived replay. PCMS omits judgement completion times. The full-reload case used only XML. Codeforces was verified through offline plugin discovery, without live requests.

## M2 — Run Katalyzer and activate standings

- [x] **M2.1** Start a separate Katalyzer process with only API access. Implement registration, exclusive rule and scoreboard ownership, session fencing, heartbeats, generation discovery and independent replay from zero.
- [x] **M2.2** Reconstruct live-v3 state and calculate standings. Deliver complete compressed snapshots, including pending counts and potential ranks. Test revision ordering, retries, burst coalescing, contest-minute refreshes and changes after the clock stops.
- [x] **M2.3** Accept results independently. Advance a contiguous checkpoint only through durable work. Show lag and incomplete work. Test out-of-order completion and rejection of stale sessions.
- [x] **M2.4** Seal the first synchronization boundary, buffer later events and require the configured workers and final scoreboard through that boundary. Activate atomically, drain buffered input and serve active contest resources.

**M2.1 verification.** All 49 tests passed in the clean offline build with the pinned dependencies. Two packaged Katalyzer processes with only common and worker configuration independently replayed the five reference updates and retained three submissions each. Replacing one session fenced the previous process while the other worker continued heartbeating. Tests also covered competing claims, API storage restart, registration retries, reconnect after early EOF, generation changes and graceful release. The observed cursor grants no durable progress.

**M2.2 verification.** The packaged worker uploaded the [reference scoreboard](../api/src/test/resources/contracts/v1/scoreboard.json) through sequence 5. South led with 7 penalty minutes and North had 32. A replacement continued at revision 2. Tests covered rejudgements, pending counts, potential ranks and margins, IOI scores, accelerated minutes, bursts, stopped clocks, gzip retries, persistence and stale writes. The pinned live-v3 composite build passed. After the final refresh scheduling change, all 54 tests passed with the published dependencies.

**M2.3 verification.** All 58 tests passed in the clean offline build with the published dependencies. On the packaged API, completing 3–5 left a 1–2 gap. Confirming those no-output inputs advanced the checkpoint to 5. PostgreSQL tests covered recovery between a result and its checkpoint, concurrent completions, transfer, changed assignments, stale sessions and generations, scoreboard coverage and new input after catch-up. The packaged scoreboard worker confirmed sequence 5 separately from delivery. The worker retry test repeated a lost checkpoint acknowledgement. The live-v3 adapter and pin stayed unchanged, so this step used the published build only.

**M2.4 verification.** All 60 tests passed in the clean offline JDK 21 build with published dependencies. The live-v3 adapter and pin were unchanged, so the composite build was skipped. The packaged API and Katalyzer activated the reference standings at sequence 5 before the optional worker joined. With PCMS, a missing required worker held readiness at HTTP 503 and the worker feed at sequence 4 while a changed verdict was buffered. Completing the missing checkpoint exposed sequence 5, preserved the WA and AC history and let the scoreboard catch up. PostgreSQL tests covered incomplete checkpoints, expired heartbeats, replaced scoreboard owners, concurrent append and activation, hidden submissions and restart with unchanged input. See [first activation](../README.md#check-first-activation).

## M3 — Deliver automatic and human commentary

- [x] **M3.1** Implement rule factories, subjects, logical keys, provenance, dependencies and explicit outcomes. Start with `ProblemFirstSolved`, `RankingChange` and `RankPredictor` to cover firsts, transitions and historical predictions.
- [x] **M3.2** Add human notes and revisions, team and problem reference conversion, permanent commentary IDs and `enteredFeedAt`. Implement same-ID corrections and retractions. Reconcile staged results before first activation.
- [x] **M3.3** Commit visible changes and corresponding durable feed records together. Verify concurrent transactions cannot expose a cursor that skips an earlier uncommitted write. Implement the internal analysis feed, replay boundary, invalidations and reconnect.
- [x] **M3.4** Implement all three literal [external CLICS routes](autoanalyst-api-design.md#external-feed-and-corrections). Test a real live-v3 consumer, duplicate delivery, unknown tokens, token continuity and corrections. Document both internal streams with wire examples.

**M3.1 verification.** All 67 tests passed in the clean offline JDK 21 build using published dependencies. The local composite build also passed at live-v3 `4db3b0c158`. Two packaged workers split the rules and committed through sequence 5. PostgreSQL retained one [first solve for submission 102](../api/src/test/resources/contracts/v1/first-solve.json), two ranking messages and an empty outcome for the wrong answer, with unchanged provenance after worker replacement. Tests covered delayed solves, rejudgement and restoration, hidden teams, first pending observations, freeze thresholds, replay from a compatible checkpoint and retries after lost acknowledgements. Commentary candidates remain private.

**M3.2 verification.** All 73 tests passed in a clean offline JDK 21 build with published dependencies. The adapter and live-v3 pin were unchanged, so the composite build was skipped. The packaged API converted [the analyst note](../api/src/test/resources/contracts/v1/note-write.json) to [canonical references](../api/src/test/resources/contracts/v1/note-content.json) and preserved IDs and `enteredFeedAt` through edits, withdrawal and restoration. The packaged PCMS replay moved first solve from submission 102 to 101. PostgreSQL tests covered activation rollback, late workers, out-of-order completion, rule upgrades, concurrent edits, retries and restart. External positions are stored with revisions. Streaming endpoints follow in M3.3 and M3.4.

**M3.3 verification.** All 79 tests passed in a clean offline JDK 21 build with published dependencies. The adapter and live-v3 pin were unchanged, so the composite build was skipped. PostgreSQL confirmed a second writer blocked behind an uncommitted feed position while readers still saw the previous cursor. Tests covered rollback of a note and both feed positions, duplicate writes, visibility changes, missing history and a concurrent note during multi-page replay. The packaged API delivered [analysis updates](../README.md#follow-the-analysis-feed) through restart and replayed the PCMS first-solve correction. The Kotlin client rejected sequence gaps and duplicate replay markers. OpenAPI and listener isolation checks passed.

**M3.4 and M3 verification.** All 80 tests passed with `./gradlew --offline --warning-mode=fail clean build` on JDK 21. The live-v3 pin and adapter were unchanged, so the optional composite build was skipped. The published live-v3 CLICS plugin consumed the [analyst note](../api/src/test/resources/contracts/v1/external-note.json) and its same-ID withdrawal over HTTP from the packaged API. The test compared collection and item reads, verified converted references and confirmed retries and priority-only edits emitted no extra events. Repeated resumes after API restart returned identical tokens and corrections. Invalid cursors returned 400. Listener isolation and commentary-only payload checks passed. The PCMS replay verified the public withdrawal of the first solve on 102 and its replacement on 101. Checked the [worker](../README.md#replay-a-staged-generation) and [analysis](../README.md#follow-the-analysis-feed) wire examples against the contract fixtures.

## M4 — Prove recovery and reconciliation

- [x] **M4.1** Handle ordinary restart, forced rebuild and changed tuning. Serve safe active reads during staging. Keep notes, edit records, overrides and feed history contest-scoped. Repeat the preservation checks with real edit data in M6.
- [x] **M4.2** Extend first activation to replacement generations. Test concurrent input on both sides of the boundary, a required worker crash, an optional worker lagging, stale writes, lost acknowledgements and API termination immediately before and after commit.
- [x] **M4.3** Replay reordered, duplicate, omitted, coalesced and changed updates. Publish a missed historical first solve once, suppress a false temporary first solve, correct a changed verdict under the existing ID and preserve an unreconstructable prediction as unverified.
- [x] **M4.4** Exercise the 120-second initial-data and 10-second inactivity defaults with controlled time. Verify nonzero exit and no activation on timeout. Simulate a transparent reconnect with persistent differences. Confirm live diagnostics and operator-triggered recovery.

**M4.1–M4.2 verification.** Focused JDK 21 integration tests passed for ordinary and forced startup, an interrupted candidate, changed input and tuning, a damaged prefix, stricter freeze, notes during staging, required worker replacement, optional lag, stale writes, lost acknowledgements and concurrent appends. The packaged worker stayed running as the API was killed inside a blocked activation transaction and again after commit. A restart recovered one activation per generation and the same three external events. Real edit preservation remains an M6 check.

**M4.3 verification.** The packaged API and Katalyzer processed three reference variants twice each. PostgreSQL comparisons matched standings, accepted outcomes and every commentary revision including external tokens on the second reconstruction. A missed solve was announced once, the superseded first solve was corrected under its original ID, and a pending prediction stayed unverified after coalescing. Focused tests covered absent evidence, delayed confirmation, unchanged notes and retry after a lost acknowledgement.

**M4.4 and M4 verification.** All 87 tests passed on JDK 21 with `./gradlew --offline --warning-mode=fail clean format build` and published dependencies. The live-v3 adapter and pin were unchanged, so the optional composite build was skipped. Controlled time verified both default deadlines. With shorter configured deadlines the packaged API exited with code 1 on initial-data and matching timeouts, leaving the previous generation active and no new candidate. A local HTTP disconnect forced live-v3 to reconnect. An omitted judgement caused a persistent discrepancy in logs and status without changing active results. An operator rebuild with corrected input moved the first solve to submission 101. Worker recovery after storing an outcome but before checkpointing closed the gap without duplicating the result.

## M5 — Restore the iCAT analyst workflow

- [x] **M5.1** Add React, strict TypeScript, Vite, React Router, Mantine and the Gradle Node build. Generate and commit API types. Configure the development proxy and production static serving under `/icat/`. Check direct navigation, unknown API routes and missing assets.
- [x] **M5.2** Implement the shared per-tab synchronizer, Zustand state, applied cursor and TanStack Query invalidations. Test reconnect, reload from zero, late responses, generation replacement, historical notification suppression and persistent connection warnings.
- [x] **M5.3** Build scoreboard, team, problem, submission, commentary, note editing and status views. Implement the edit-batch API and seed one observation through HTTP. Show filtered activity and the contest timeline. Resolve the [legacy scoreboard and activity callers](autoanalyst-api-design.md#compatibility-and-design-limits) explicitly.
- [x] **M5.4** Use the same panels for standalone pages and [FlexLayout workspaces](autoanalyst-api-design.md#icat-workspaces). Start with the classic 2×2 filters. Add presets, independent pause, sorting, resizing, named layouts and reset. Preserve reading position and drafts across navigation.
- [x] **M5.5** Run Playwright against packaged processes and a disposable PostgreSQL database. Port the [PR #68 scenario](https://github.com/icpc-live/autoanalyst/blob/7753fa6bfd858347cfae1ab0eec5e70361635983/tests/e2e/test_contest.py) to observable v3 behavior.

### Delivery order for M5

M5.3 separates read-only views, note editing and seeded activity.

| Step | Deliverable | Check before continuing |
|---|---|---|
| M5.1 | Serve the React shell on `/icat/contests/{contestId}/` with a status page, a development proxy and bundled assets. Pin Node and npm inputs, generate TypeScript from internal OpenAPI, and wire lint, unit tests and type freshness into Gradle. | A direct status link opens in development and from a packaged API. Missing assets and unknown API calls stay 404. A backend-only test requires no Node build. |
| M5.2 | One feed per tab. Keep normalized resources and the applied cursor in memory. Use TanStack Query for current snapshots and filtered reads. Expose replay, disconnected, rebuilding and restricted-history states. | Replay the Kotlin fixtures in TypeScript. Force a reconnect and a generation switch while a scoreboard request is outstanding. Reject stale responses, discard removed items, and show no historical alerts. |
| M5.3a | Share read-only scoreboard, team, problem and submission panels between routes. Link verdict history and contest status. Migrate the old scoreboard and teams calls to the v1 resources. | Verify official ranks, penalties, attempts and first solve. Open team and problem links directly and navigate back without losing filters. |
| M5.3b | Add commentary and analyst note creation, revision, withdrawal and restoration. Resolve team and problem references, retain drafts, and distinguish unverified observations from withdrawals. | Retry a lost response with the same request ID. Preserve edits on a revision conflict. Check the CLICS item and stream after a correction. |
| M5.3c | Submit one idempotent edit batch over HTTP. Link the contest timeline to team and problem filters. Document the migration of the optional legacy activity estimate separately from actual edit counts. | South's `A.cpp` appears once after duplicate delivery and remains visible after a rebuild. Real Git capture, attribution and interactive charts follow in M6. |
| M5.4 | Compose those panels with FlexLayout. Start with the classic 2×2 workspace, then add the other presets and named local layouts. Keep each panel's filters, pause, pins and reading position independent. | Pause one panel, change another's filters, then resume and reload. Check keyboard navigation and saved layouts. Both panels share a single stream. |
| M5.5 | Run Chromium against packaged services and PostgreSQL on the reference contest. Add the scenario to the root build and CI with failure traces. | South ranks first with 7 minutes and North second with 32. Verify three submissions, both solves, the wrong answer, one edit and a live analyst note. Keep the rejected-submission commentary assertion with the rule port in M7.1. |

**Verify** first solve, WA/AC history, penalties, navigation and seeded activity in Chromium. Submit an analyst note in iCAT and observe it through live NDJSON and both commentary reads. Pause one panel while a second continues updating from the same connection.

**M5.1 verification.** The packaged API test checks the internal status path, static assets, listener isolation and missing routes. `:icat:build` checks the Vite proxy, status fixture, strict types, style and OpenAPI freshness. `:api:integrationTest` ran independently before adding the frontend build.

**M5.2 verification.** `:icat:check` passed the fragment, gap, reconnect, notification, reload and cutover cases. A held scoreboard response resolves after its replacement without overwriting it.

**M5.3a verification.** `:icat:check` verified official standings and retained ranks under filtering against the shared scoreboard fixture. Browser navigation follows in M5.5.

**M5.3b verification.** The TypeScript client test reuses the same request after a lost response and stops on a revision conflict. Browser draft and correction checks follow in M5.5.

**M5.3 verification.** The packaged API and Kotlin client submitted and retried a fixture over HTTP, rejected a changed batch and an invalid path, checked team, problem and time filters, then forced a rebuild. The edit and its single invalidation survived. `:icat:check` passed. M5.5 covers the pages in Chromium.

**M5.4 verification.** `:icat:check` verified all four preset geometries and priority filters. Chromium loaded the classic 2×2 layout, paused one panel with Enter, received a message in another, resumed, navigated away and restored scroll, dragged a splitter, opened and closed a standings tab, saved and reloaded a named layout, retained a pin and reset to the preset. One stream served the tab across routes.

**M5.5 verification.** JDK 21 `./gradlew --offline --warning-mode=fail clean build` passed with 35 JVM unit tests, 53 integration tests, the packaged Chromium scenario, the OpenAPI export and 8 frontend tests. After extending workspace coverage, `./gradlew :icat:format e2eTest :icat:check` and the root build passed again. The browser confirmed both ranks and penalties, first solve, WA/AC history, one seeded edit, the live note and both external reads, corrections, conflict handling, withdrawal and restoration. CI retains traces on failure. The published live-v3 pin and adapter did not change, so the optional composite check was skipped. Real capture and interactive charts remain in M6. Rejected-submission commentary remains in M7.1.

## M6 — Collect and attribute real edits

- [x] **M6.1** Implement Kotlin capture for local directories and CDS backups with native Git, team isolation, capture manifests and simulation from recorded history. Test failed fetches, paths, timestamps and autosaves without content changes.
- [x] **M6.2** Process immutable commit pairs independently of capture. Submit idempotent edit batches. Resume from the last acknowledgement after an outage and verify a standalone rescan cannot double-count edits.
- [x] **M6.3** Port the inference precedence with reference examples. Support later inference revisions, time-scoped assign, ignore and clear operations through the API, CLI and iCAT. Keep evidence and manual history separate.
- [x] **M6.4** Complete file views, activity buckets, timeline filters and interactive ECharts. Invalidate old and new assignments while retaining chart zoom. Repeat the M4 rebuild checks with edits and overrides arriving during staging.

**Verify** with a second end-to-end case using real captured files. Take the API offline, collect more commits, reconnect and retry a lost acknowledgement. Confirm each edit appears once and clearing an override reveals the latest applicable inference.

**M6.1a verification.** `:code-analyzer:test` and `:code-analyzer:installDist` passed with a temporary native Git repository. The local capture test covers nested names, symlink exclusion, unchanged content and timestamp changes.

**M6.1 verification.** `:code-analyzer:test` and `:code-analyzer:installDist` passed. A loopback CDS served multiple team archives, a failed download, a traversal entry and a corrupt ZIP. The collector kept the previous team snapshots, retained Vim autosave metadata and replayed the commit sequence at double speed.

**M6.2 verification.** The analyzer tests diffed immutable blobs, including first creation, replacements, a zero-line autosave and deletion. After a simulated lost receipt, restart and a standalone rescan produced identical batches and one contiguous acknowledgement. The packaged API duplicate and forced rebuild test passed with regenerated types.

**M6.3 verification.** The filename precedence tests and `:icat:check` passed. The packaged HTTP test submitted an edit and decisions during staging, checked interval boundaries, duplicate and conflicting requests, revision histories, ignored activity, assignment and clearing after later inference. The CLI and Chromium workflow are exercised in M6.4.

**M6.4a verification.** The packaged API tests checked visible verdict counts, distinct teams, lines added, filtered team and problem resources, empty group selection, invalid bucket widths, edit pagination and the staged replacement scenario.

**M6.4 verification.** JDK 21 `./gradlew --offline --warning-mode=fail clean :icat:format build` passed with 39 JVM unit tests, 54 integration tests, 2 Chromium scenarios, the OpenAPI export and 8 frontend tests. The packaged analyzer captured three edits across an API outage. A proxy returned HTTP 503 after a successful write. Restart and rescan left exactly three observations. Chromium verified live reassignment, preserved chart zoom and interval selection, clearing a time-scoped override, and timeline filters. The optional live-v3 composite check was skipped because the adapter and pin are unchanged.

## M7 — Complete analysis and rehearse deployment

- [ ] **M7.1** Port remaining contest transitions, all-problems and all-teams milestones and rejected-submission rules. Compare against legacy examples. Run source-dependent work in an optional process using privileged API reads and PostgreSQL artifacts. Test `SmallFixAfterAccepted` reuse with changed predecessor, verdict, content, unavailable files and completed negative results.
  - [x] **M7.1a** Port `ContestStatusTransitions`. `:katalyzer:test` passed for the legacy 0/240/300 minute announcements, repeated metadata, a coalesced finish, an unscheduled freeze and checkpoint resume.
  - [x] **M7.1b** Port `AllProblemsSolved` and `AllTeamsSolvedOneProblem`. `:katalyzer:test` passed against the legacy closing times, reordered and duplicate runs, hidden entities, rejudgement, restoration and checkpoint replay.
  - [x] **M7.1c** Port `RejectedSubmissions`. Verified the legacy WA, non-penalty CE and pending-attempt examples, cross-problem history, inclusive rank threshold and corrected verdicts.
  - [x] **M7.1d** Collect live-v3 submission archives asynchronously with bounded concurrency and persist immutable artifacts in PostgreSQL. Verify finite retries, exhausted failures across restart, duplicate manual requests and reuse across forced rebuilds. Test the [manual retry procedure](autoanalyst-api-design.md#submission-source-collection-and-manual-retry) against the packaged API and document the verified command in the README.
  - [ ] **M7.1e** Run `SmallFixAfterAccepted` in an optional worker. Verify deferred work and reuse of completed positive and negative results.
  - [ ] **M7.1f** Exercise the complete rule set with missing sources, replay and corrections.

**M7.1a–c verification.** JDK 21 `./gradlew --offline --warning-mode=fail clean build` passed with 44 JVM unit tests, 54 integration tests, 2 Chromium scenarios, the OpenAPI export and 8 frontend tests. The main example now runs seven rules. The reference contest produced eight automatic messages in the external stream. Replacing the second submission's AC with WA withdrew the all-teams milestone and produced a rejection. Restoring AC withdrew that rejection and restored the milestone's original ID and `enteredFeedAt`. The tests used the pinned live-v3 libraries. No local live-v3 checkout was available for the optional composite check.

**M7.1d verification.** JDK 21 `./gradlew --offline --warning-mode=fail clean build` passed with 48 JVM unit tests, 55 integration tests, 2 Chromium scenarios, the OpenAPI export and 8 frontend tests. The packaged API validated the example configuration with collection enabled and disabled. Local replay discovered a pending submission's ZIP. An HTTP fixture held a download through activation and verified bounded concurrency, failure exhaustion, archive deduplication, forced rebuild, the documented [curl retry](../README.md#inspect-and-retry-a-download), a duplicate request and exact binary retrieval. Tests also covered source visibility on the worker target, listener isolation, archive integrity, redirects and local path confinement. The optional composite check was skipped because the live-v3 pin and adapter were unchanged.

- [ ] **M7.2** Implement the [standalone YAML recomputation job](autoanalyst-api-design.md#historical-recomputation). Test earlier context outside the selected interval, a fixed upper bound, dry run, interrupted staging, atomic application and conflicts with live results. A rule fix producing an explicit empty outcome retracts only the covered claim.
- [ ] **M7.3** Package distributions, static assets, manifests, checksums and Compose examples. Verify committed application, configuration and live-v3 revisions. Exercise offline installation, a single-worker update, an iCAT update with an open tab and a compatible rollback.
- [ ] **M7.4** Finish operator diagnostics, restart policies and shutdown handling. Rehearse a contest-only Flyway change on disposable databases and compare the upgraded schema with a fresh installation. Adapt the [recovery runbook](generation-recovery.md) to the actual schema and practice recovery from a runaway rule.
- [ ] **M7.5** Run a single-host rehearsal from the packaged bundle with a real browser, local upstream, backup collector and broadcast consumer. Record revisions, commands, outcomes and known gaps. Review readiness before opening the first v3 PR.

**Verify** the operator can identify a stalled worker, investigate a failed synchronization, deploy a committed fix and resume without reannouncing old commentary or losing human work. Keep automated backups, Prometheus and AI inference outside this milestone.

## Build and CI

The [push workflow](../.github/workflows/build.yml) runs the working checks on every branch. The tasks below cover the JVM modules, frontend, generated contracts and packaged Chromium scenario. Use local fixtures, no live credentials and no Docker dependency for ordinary tests. Retain test reports and sanitized failure diagnostics.

| Command | Purpose |
|---|---|
| `./gradlew format` | Apply Kotlin and frontend formatting locally |
| `./gradlew lint` | Read-only ktlint, compiler, ESLint, strict TypeScript and Prettier checks |
| `./gradlew test` | Kotlin unit tests and frontend Vitest / React Testing Library tests |
| `./gradlew integrationTest` | Database, HTTP, adapter and protocol tests |
| `./gradlew e2eTest` | Packaged API, Katalyzer and Chromium on the reference contest |
| `./gradlew generateApiTypes` | Regenerate committed iCAT types from OpenAPI |
| `./gradlew check` | Run lint, unit, integration, end-to-end and generated-type freshness checks |
| `./gradlew build` | Run checks and assemble distributions |

Use `./gradlew build` in CI and targeted tasks locally. Keep backend-only iteration available through module tasks. Require explicit review of changed contract fixtures. Never let generation silently overwrite a stale checked-in file and pass CI.

**Optional scale exercise.** If inexpensive, add a manual `./gradlew contestScaleTest` using 150 teams, 12 problems, five hours, 10,000 submissions, bursts of 100 per minute and 10 analysts plus 10 observers. Measure through the first eligible live commentary after a full rebuild. The [five-minute goal and other optimizations](autoanalyst-api-design.md#deployment-scale-and-optional-goals) are advisory. Skip them if they complicate the implementation.
