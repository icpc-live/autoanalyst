# Working on AutoAnalyst

Read the [v3 design](docs/autoanalyst-api-design.md) for system behavior and the [implementation plan](docs/implementation-plan.md) for the current milestone. Check `git status --short --branch` before changing anything. Preserve unrelated work.

## Workflow

- Develop directly on `autoanalyst-v3`. The legacy implementation was removed in the first rewrite commit. Keep commits focused and descriptive. Leave `master` on the legacy version and defer the first PR until v3 works. Skip feature branches and intermediate PRs.
- Update the checklist with the code. Check off verified work only. Record milestone verification and explain skipped checks. Update the design, configuration examples, contract fixtures and generated types when their behavior changes.
- Prefer the simplest implementation for one contest server. Treat the [scale goals](docs/autoanalyst-api-design.md#deployment-scale-and-optional-goals) as optional.

## Build and verification

Use JDK 21 and the repository Gradle wrapper. Follow the [shared build conventions](README.md#build) when adding modules and dependencies. Run focused tests while editing, then the relevant [root checks](docs/implementation-plan.md#build-and-ci) as they become available. Use `./gradlew check` for full verification and `./gradlew build` for distributions. Keep tests deterministic with local feeds, disposable PostgreSQL and temporary repositories.

Use the [reference contest](tests/e2e/contest.ndjson) for replay tests. Inspect its original assertions with `git show 7753fa6:tests/e2e/test_contest.py`. Consult the [legacy test instructions](https://github.com/icpc-live/autoanalyst/blob/7753fa6bfd858347cfae1ab0eec5e70361635983/tests/e2e/README.md) only in a separate legacy checkout.

Avoid the legacy remote `KatalyzerV2Test`. Never use real contest credentials, databases or team backups in tests.

## Boundaries to preserve

- Only the API accesses PostgreSQL. Keep clients on HTTP. Prefer existing live-v3 behavior and isolate library types behind adapters. Own the versioned wire and persistence formats.
- Filter frozen verdicts by submission time before storage, logging or distribution. Keep privileged sources, secrets and internal controls off the external commentary listener.
- Keep staged analysis private. Check writer authority and advance checkpoints only through contiguous durable results. Preserve commentary IDs, `enteredFeedAt` and feed continuity. Test retries and recovery for changes to these paths.
- Maintain compatibility within a contest and keep the external CLICS contract stable across contests. Keep one `schema.sql` on `master`. Add forward migrations only on `contest/<id>` branches and fold them into the schema when bringing changes back.

## Operations

Keep contest configuration in its own Git repository and secrets outside Git. Commit deployment inputs before deploying and record revisions. Investigate synchronization failures immediately. Avoid automatic restarts that hide them. Never reset a contest database. For exceptional cleanup follow the [recovery runbook](docs/generation-recovery.md) during downtime with verified recovery sources.
