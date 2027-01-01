# Installing and updating AutoAnalyst

Use a separate site directory, configuration Git repository and Compose project for every rehearsal and contest. Keep credentials outside both repositories. Only the API connects to PostgreSQL.

## Prepare the release

Use JDK 21, Git and Python 3.9+ on the build machine. For a fresh practice repository, run these commands at the application root. Choose a new directory outside the application checkout.

```sh
config=/path/to/practice-config
cp -R examples/config "$config"
cp deploy/config/*.yaml "$config/"
cp tests/e2e/contest.ndjson "$config/cds/"
git -C "$config" init
git -C "$config" add .
git -C "$config" commit -m "Configure practice contest for Compose"
./gradlew --warning-mode=fail -PcontestConfig="$config" releaseBundle
```

For an actual contest use the reviewed contest repository instead. Commit application, configuration and any local live-v3 changes first. Tag official application releases. Pass `-PliveV3Path=/path/to/live-v3` for a composite build. Keep the full `liveRevision` in the version catalog aligned with the JitPack pin. Packaging checks that prefix offline and records the full pin or the clean composite HEAD. Use a stable checkout throughout the build. Rehearse with `--offline` and `npm_config_offline=true` after caching Gradle, the pinned Node distribution, browser and npm dependencies.

The same property works with `releaseApi`, `releaseKatalyzer`, `releaseCodeAnalyzer` and `releaseIcat`. Each invocation replaces the corresponding file under `build/releases/autoanalyst-{bundle,api,katalyzer,code-analyzer,icat}.zip`. Keep each deployed archive with the printed SHA-256 digest and transfer it over a trusted channel. Compare the digest **before** executing tools from the archive. Embedded checksums detect accidental damage.

`release.json` records application, configuration and live-v3 revisions, application tags, the baseline schema checksum and the included component hashes. Packaging retains local `refs/autoanalyst/releases/<commit>` in each input checkout. Preserve these repositories or mirror those refs separately. The installer checks the committed site configuration and retains its revision there too. No push is required. Each bundle carries practice examples only. Deliver the actual configuration as a separate Git checkout at the recorded commit. Keep secrets, ignored files, symlinks and mutable input outside it.

## Offline installation

Use a POSIX host with Git, Python 3.9+, unzip, Docker Engine and Docker Compose v2. On a connected machine with the contest server's architecture, extract the full bundle into a fresh directory and run `sh images.sh save` there. Transfer `runtime-images.tar` and `runtime-images.sha256` separately alongside the release. Keep the same runtime images for component updates. The image archive includes the JRE with Git and curl, plus PostgreSQL 18.

On the server extract the verified bundle into a new release directory and place the two image files beside `images.sh`. Prepare a fresh, private site. These commands assume the host user owns both directories. Use a unique project name and a clean shell without conflicting Compose environment variables.

```sh
release=/srv/releases/practice-a
site=/srv/autoanalyst/practice
sh "$release/images.sh" load
mkdir -m 700 "$site"
cd "$site"
git clone --no-local /path/to/practice-config config
mkdir -m 700 secrets
mkdir history incoming
printf 'COMPOSE_PROJECT_NAME=aa-practice\nCOMPOSE_PROFILES=database\nAA_UID=%s\nAA_GID=%s\n' \
  "$(id -u)" "$(id -g)" > .env
```

Provision a nonempty random password at `secrets/postgres-password`. Keep the parent private and make the mounted file readable by the API and PostgreSQL container users. On a fresh practice site, `openssl rand -hex 32 > secrets/postgres-password` followed by `chmod 0444 secrets/postgres-password` inside the mode 0700 directory suffices. Never replace the password file on an existing installation as a way to change the database password.

```sh
python3 "$release/deploy.py" verify --root "$site"
python3 "$release/deploy.py" install --root "$site"
docker compose config --quiet
docker compose up -d --pull never --wait postgres
docker compose up -d --pull never api main
curl -fsS --retry 30 --retry-delay 2 --retry-connrefused http://127.0.0.1:8100/health/ready
curl -fsS http://127.0.0.1:8100/api/v1/contests/practice/workers
```

`install` prepares iCAT, API and main. Compose validation uses one-off containers with no dependencies or image pulls. The installer seeds `compose.yaml` once. Review changes to that file manually on later releases. The API serves `/icat/contests/practice/status` on port 8100. Check the active generation, worker sessions and checkpoint lag there or through the API. Port 8099 serves broadcast commentary. Both bind to host loopback. Route only authorized traffic, especially for internal control and source routes. Keep PostgreSQL private. Omit the `database` profile and the PostgreSQL startup command when the API configuration points at an external database.

For optional services append `,sources,analyzer` as appropriate to `COMPOSE_PROFILES`, install with the explicit list `install icat api main sources code-analyzer` and start the selected services too. Configure source acquisition on the API before using the source worker. The analyzer reads `incoming/` and stores team Git history under `history/`. Mount any additional secret files only into services that need them. Keep site data, logs, secrets and releases separate. Stop inactive projects. Inspect `docker compose ps` and `docker compose logs --tail 100` on failures. Investigate synchronization failures before restarting.

## Update one component

Review protocol, data and configuration compatibility first. Extract the trusted new archive under a different path. Keep the previous archive and its extracted directory intact. Use the contest ID from the configuration and supply `--url` if the internal base URL differs.

```sh
next=/srv/releases/practice-b
python3 "$next/deploy.py" update main --root "$site" --contest practice
python3 "$next/deploy.py" update icat --root "$site"
```

The example uses a full bundle. A component archive works for the named component alone. Update `main` and `sources` independently with the Katalyzer archive. The installer verifies checksums, stages files under `applications/<service>/` and runs `validate-config` before stopping that JVM. It switches `current` atomically, retains `previous` and recreates only the selected service. Inspect `applications/<service>/current/release.json` for its identity. The tool checks the mounted release, API readiness and active generation, and waits for a fresh worker session to receive the head. Main must also close its checkpoint gaps. For Code Analyzer verify capture and delivery in its logs after the mount check.

If verification fails after the switch, inspect logs, container state and `/api/v1/contests/<id>/workers`. A lost worker release can require explicit session replacement. Confirm that the old process is gone before replacing its session. No automatic rollback occurs.

iCAT publishes new assets under `web/assets/` before replacing `web/index.html`. Reload to enter the new version. Retain old assets through the contest for existing tabs. No JVM restart is needed.

## Compatible rollback

Use the previous bundle for each affected service. Restore its configuration revision first if needed, considering every service that shares it. Check all applied migrations, worker state and client compatibility manually. The tool compares retained files and refuses an API rollback across different baseline schema hashes. That check cannot determine compatibility with contest-specific migrations.

```sh
python3 "$release/deploy.py" rollback main --root "$site" --contest practice
python3 "$release/deploy.py" rollback icat --root "$site"
```

Check the live contest, worker progress and existing commentary again. Reverting binaries leaves durable results in place. Correct bad results with scoped recomputation or a deliberate rebuild. Never reset a contest database.

## Native operation

With JDK 21 and Git available, select a separately committed native configuration with reachable host names, the password path and `icatDirectory: ../web`. Use `--native` on install, update and rollback. The tool validates and switches files. Stop only the affected JVM before switching and start it again yourself. For example, run these commands in separate terminals from the site root.

```sh
applications/api/current/bin/api serve --config "$PWD/config"
applications/main/current/bin/katalyzer serve --config "$PWD/config" --worker main
```

Check readiness, worker session IDs, progress and commentary after each switch. iCAT updates apply immediately in either mode.

## Monitor a running site

Open `/icat/contests/<id>/status`. Compare the generation being received with the checkpoint generation. The first incomplete range and lag reflect durable completion. A worker may receive the entire stream while waiting for one unavailable source. A heartbeat marked overdue uses the configured API threshold. Check the process, API failures and ownership before replacing a session. An idle contest alone is normal.

```sh
base=http://127.0.0.1:8100
contest=practice
curl -fsS "$base/health/live"
curl -fsS "$base/health/ready"
curl -fsS "$base/api/v1/contests/$contest/status"
curl -fsS "$base/api/v1/contests/$contest/workers"
docker compose ps -a
docker compose logs --tail 100 api main
df -h .
du -sh history applications web
```

- During synchronization, check the phase, discrepancy age, last successful REST check or full poll, progress toward the staged boundary and buffered count. A successful check can still find disagreements. Persistent differences need operator review. The timestamps cannot prove continued upstream connectivity.
- Compare `checkpoint_accepted` counts by rule across adjacent ranges. A spike warrants inspection of `analysis_result` using `docs/generation-recovery.md` in the release directory. Check `rule_failed` for rule, version, input sequence and subject. Cross-reference `worker_registered` and `replay_started` in the same process.
- The API reports the last accepted edit batch. Check Code Analyzer logs for `backups_read`, `capture_skipped`, `capture_complete`, `batch_accepted` and `analyzer_failed`. Compare the Git head and acknowledged commit in `capture_complete` and watch pending batch count and free bytes. An unchanged backup need not create a new commit. Only the collector knows what has not reached the API.
- `process_started` records installed application, configuration and live-v3 commits when available. Compare the release records, the actual configuration HEAD and the running process logs when debugging mixed versions. Inspect the host directly for storage and PostgreSQL volume usage. The artifact byte count excludes indexes, metadata and WAL.

## Shutdown and restart

Stop capture and workers before the API so that pending ref updates and session releases can finish. Stop finite jobs separately. Leave the database up until all writers have stopped. Keep the prior site stopped when switching contests.

`common.yaml` sets `shutdownGracePeriod`, default 30 seconds. The API accepts a per-service override in `api.yaml`. Set `AA_STOP_GRACE` in the site's `.env` above the longest application budget, allowing time for the JVM to exit. The default is 45 seconds. Code Analyzer retains pending captures in Git. Re-run `drain` or restart `serve` with the same repository. A worker that cannot release its session logs `worker_release_failed`. Check the old process is gone and use its exact session ID for replacement. Resume an interrupted recomputation with the same unchanged YAML unless the job was discarded.

Applications default to no automatic restart. Keep the API stopped after a failure for immediate diagnosis. PostgreSQL defaults to `unless-stopped`. The Compose example supports `AA_POSTGRES_RESTART`, `AA_MAIN_RESTART`, `AA_SOURCES_RESTART` and `AA_ANALYZER_RESTART` overrides. Keep the defaults during investigation. Compose cannot distinguish failure codes when restarting containers. Avoid loops that hide configuration errors or ownership conflicts. Check `docker compose config` and recreate affected services after policy changes. One-off jobs use `docker compose run --rm --no-deps`.

| Exit | Operator action |
|---|---|
| 1 | Inspect the component error event, listener binding, database connectivity or worker assignment. |
| 2 | Correct command arguments or configuration, validate offline and commit the fix. |
| 3 from API | Inspect `migration_failed`, the deployed schema and Flyway history. Never reset or silently repair history. |
| 4 from API | Inspect `synchronization_timeout` or `synchronization_failed` immediately. Check upstream access, the reported phase and sample differences before restarting. |
| 3 from recomputation | Review the JSON report for deferred work or conflicts. |

SIGTERM is an operator stop and may appear as exit 143. Check `listener_stopped` for each API listener and `shutdown_complete` for clients. Investigate `shutdown_timeout` or `background_shutdown_timeout` and verify the persisted state before resuming.
