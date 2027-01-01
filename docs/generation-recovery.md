# AutoAnalyst runbook — runaway rule or oversized generation

Use this runbook during downtime with the v3 PostgreSQL schema. The two SQL files below were exercised on disposable databases. Compare them with the deployed schema and contest migrations before any change. A generation's `state` selects the active and staged records. There is no separate active pointer to edit.

## 1. Stop growth and preserve the recovery path

1. Stop the suspected worker and any recomputation jobs. Suspend their automatic restarts. Disable the faulty rule or pin a known-good build in the configuration that will be used on restart.
2. Stop AutoAnalyst and the other writers. Pause external traffic. Continue Git capture separately if the collector can retain unacknowledged batches. Record the last accepted batch, each affected generation's last committed AutoAnalyst sequence and any collection gap. The live-v3 flow may expose no upstream cursor.
3. Check free space on the data and write-ahead log (WAL) volumes. Restore headroom before further writes if either is near exhaustion. Never delete PostgreSQL files by hand.
4. Verify a restorable backup or snapshot on independent storage. Save a bounded sample of the faulty output, input sequences and rule version. Do not fill the affected disk with a second copy of the database.

From the affected site check `docker compose ps -a`, `docker compose logs --tail 100`, `df -h` and the release records in `applications/*/current/release.json`. For a site with both optional profiles, stop the clients before the API. Omit absent services. Stop jobs, remote workers and independent collectors separately. Leave PostgreSQL running.

```sh
docker compose stop sources main code-analyzer
docker compose stop api
docker compose exec postgres psql -X -v ON_ERROR_STOP=1 -U autoanalyst -d autoanalyst
```

For the repair use a trusted `psql` client with access to this release's `docs/recovery/` directory. When using `docker compose exec`, first copy the reviewed files into a private temporary directory inside that database container. Keep a transcript on independent storage. Reconnect after any failed transaction and repeat the preview.

## 2. Inspect PostgreSQL directly

Connect using the deployment's existing PostgreSQL connection settings with `psql -X -v ON_ERROR_STOP=1`. Run these read-only checks first.

```sql
\conninfo
BEGIN READ ONLY;
SELECT current_database(), current_user, pg_is_in_recovery();

SELECT pid, usename, application_name, state, xact_start
FROM pg_stat_activity
WHERE datname = current_database() AND pid <> pg_backend_pid()
  AND backend_type = 'client backend'
ORDER BY xact_start NULLS LAST;

SELECT c.oid::regclass AS relation, c.relispartition AS partition,
       c.reltuples::bigint AS estimated_rows,
       pg_size_pretty(pg_total_relation_size(c.oid)) AS total_size
FROM pg_class AS c
JOIN pg_namespace AS n ON n.oid = c.relnamespace
WHERE c.relkind IN ('r', 'm')
  AND n.nspname NOT IN ('pg_catalog', 'information_schema')
  AND n.nspname !~ '^pg_(toast|temp)'
ORDER BY pg_total_relation_size(c.oid) DESC
LIMIT 30;
COMMIT;
```

Check that this is the intended database and primary. Resolve remaining application connections and restart sources before modifying anything. Sizes include indexes and TOAST. The query lists physical partitions separately. Row estimates can be stale or unknown (`-1`).

Use `\dt` and `\d+ schema.relation` to inspect the deployed schema, partition bounds, indexes, triggers, and incoming and outgoing foreign keys. Read the corresponding migrations. Look up the contest, active and staged generation IDs, last known-good generation, rule and version, worker session, job ID and highest committed cursors. Record sizes of the two shared feeds and artifact tables too. A large table alone does not establish which writer caused the problem.

In `psql` set the exact contest and inspect the affected generations. These aggregate queries can be expensive on large histories. Start with one suspected generation and inspect ranges of `written_order` if necessary. Avoid selecting raw outcomes, source bytes, edit payloads or credentials.

```sql
\set contest practice
BEGIN READ ONLY;
SELECT id, state, boundary_sequence, through_sequence, ingested_sequence, tuning_hash
FROM public.generation WHERE contest_id = :'contest' ORDER BY id DESC;
SELECT worker_id, session_id, generation_id, received_through, last_heartbeat_at, closed_at
FROM public.worker_session WHERE contest_id = :'contest' ORDER BY last_heartbeat_at DESC LIMIT 30;
SELECT generation_id, worker_id, completed FROM public.worker_progress
WHERE contest_id = :'contest' ORDER BY generation_id DESC LIMIT 30;
SELECT j.generation_id, j.job_id, j.started_order, j.finished_order, r.rule_id,
       count(*) AS results, bool_or(r.applied) AS any_applied
FROM public.recomputation_job j JOIN public.recomputation_result r USING (contest_id, job_id)
WHERE j.contest_id = :'contest' GROUP BY 1,2,3,4,5 ORDER BY results DESC LIMIT 30;
SELECT a.through_sequence AS analysis_head, c.through_sequence AS external_head
FROM public.analysis_stream a JOIN public.commentary_stream c USING (contest_id)
WHERE a.contest_id = :'contest';
COMMIT;
```

Set `bad` to the observed generation number. Match the worker and version with the deployed configuration and `checkpoint_accepted` logs.

```sql
\set bad 42
SELECT rule_id, rule_version, config_hash, session_id, count(*) AS results,
       min(written_order), max(written_order), sum(pg_column_size(outcome)) AS outcome_bytes
FROM public.analysis_result WHERE contest_id = :'contest' AND generation_id = :bad
GROUP BY 1,2,3,4 ORDER BY results DESC LIMIT 30;
```

## 3. Choose the smallest repair

| Finding | Action |
|---|---|
| Unpromoted job grew | Use the private job procedure below. Record the abandoned ID in the incident log. |
| One rule grew and the input log is intact | Remove only the identified faulty outputs after preserving externally referenced identities and dependencies. Use a corrected, scoped recomputation for affected subjects. Check whether the worker checkpoint also covers healthy rules. |
| Disposable staging or retired generation | Quarantine the stage and trim the offending rule's results. Retain generation metadata and input events. |
| Active generation affected | Keep traffic offline. Correct delivered claims first if possible. Activate a verified replacement through the application before trimming retired output. Never flip a retired generation back to active by hand. If recovery cannot fit, add capacity or restore to another volume. |
| Shared feed grew | Follow section 5. Purging a generation alone may have little effect. |

A previous generation can be stale. Upstream reconstruction can omit intermediate transitions. Prefer retained input history when available. If restoring a backup, account for later analyst notes, edits and externally delivered commentary before reopening.

## 4. Review and execute one batch

**Keep `generation_event`, `scoreboard`, `worker_session`, `worker_progress` and both journals intact.** The result rows reference the input event and writer session. Generation IDs, progress and the feed sequence counters are never recycled. Preserve `note_request`, `commentary`, `commentary_revision`, `edit_batch`, `file_mapping`, `submission_source` and `source_artifact` across all repairs. Do not use cascading deletes.

### Runaway rule

The [rule repair](recovery/trim-rule.sql) only accepts a staged, aborted or retired generation with a separate, verified active generation in the same contest. For an active fault, first install a fixed rule with a new version. Use a scoped dry run and then a distinct apply job for corrections. With clients paused, use `api serve --config <directory> --rebuild-contest` and the required workers to activate a replacement. Review the new feed heads, old generation state and sampled standings, then stop writers again. If no trustworthy active generation exists, stop here and recover from independent storage.

Replace every example value with the inspected identifiers. Choose at most 10,000 consecutive write positions. Gaps in `written_order` are normal. Run the first block alone. Inspect the row count and sample sequence range, then compare with the incident evidence. Use `ROLLBACK` if anything differs.

```sql
BEGIN;
SET LOCAL lock_timeout = '3s';
CREATE TEMP TABLE incident ON COMMIT DROP AS
SELECT :'contest'::text contest, 41::bigint keep_id, :bad::bigint bad_id, 'staged'::text expected_state,
       'RejectedSubmissions'::text bad_rule, 'v1'::text bad_version, 'REPLACE_HASH'::text bad_hash,
       'REPLACE_SESSION'::text bad_session, 5001::bigint first_write, 6000::bigint last_write, 1000 expected_rows;
SELECT count(*), min(sequence), max(sequence), min(written_order), max(written_order)
FROM public.analysis_result r CROSS JOIN pg_temp.incident i
WHERE r.contest_id = i.contest AND generation_id = bad_id AND rule_id = bad_rule
  AND rule_version = bad_version AND config_hash = bad_hash AND session_id = bad_session
  AND written_order BETWEEN first_write AND last_write;
```

Only after verifying the preview, run `\i docs/recovery/trim-rule.sql` from the release root in this transaction. Inspect `public.generation` and repeat the same count query. Commit explicitly with `COMMIT` only when the count is zero, the active generation is unchanged and the expected state is now `aborted` or `retired`. The first successful staged batch marks the generation aborted. Workers cannot reuse results in aborted generations. For subsequent batches use `expected_state = 'aborted'`. Retired results can be reused by matching versions, so keep the faulty version disabled. After interruption check committed state and ranges before resuming.

### Unfinished private recomputation

Start a separate transaction. Verify the job request, generation and `started_order`. Every outcome must still be private. Choose a range containing at most 10,000 subjects for a single rule.

```sql
BEGIN;
SET LOCAL lock_timeout = '3s';
CREATE TEMP TABLE incident ON COMMIT DROP AS
SELECT :'contest'::text contest, 41::bigint generation, 'REPLACE_JOB'::text bad_job, 4700::bigint started,
       'RejectedSubmissions'::text bad_rule, 'submission:101'::text first_subject,
       'submission:101'::text last_subject, 1 expected_rows;
SELECT count(*), bool_or(applied) FROM public.recomputation_result CROSS JOIN pg_temp.incident
WHERE contest_id = contest AND job_id = bad_job AND rule_id = bad_rule
  AND subject BETWEEN first_subject AND last_subject;
```

If the count matches and no row was applied, run `\i docs/recovery/discard-job.sql` and repeat the preview. The [job repair](recovery/discard-job.sql) rejects completed jobs, applied rows and count mismatches. Use `COMMIT` after checking the zero count. Keep the job registration for provenance. **Never resume a discarded job ID** because the API can still accept staging under it. Record the ID as abandoned and use a fresh one for any later job.

After each batch record the affected range, monitor WAL and disk headroom and repeat the size checks. Ordinary vacuum makes space reusable within PostgreSQL. It may leave filesystem usage unchanged. Avoid `VACUUM FULL` unless there is room for a full rewrite and time for the exclusive lock.

## 5. Protect feed continuity

- **Shared logs intact.** Preserve cursors. Use normal AutoAnalyst reconciliation to emit corrections and invalidations. Check whether replay would still deliver excessive or invalid payloads.
- **Internal analysis feed oversized.** Avoid cutting holes in the log. If space permits, keep it and restore service from a verified consistent state. If pruning is unavoidable, use tested application serialization and replay code to rebuild a complete baseline and verify client resynchronization before switching. Without a supported cursor reset and replay procedure, provision capacity or restore a consistent backup. Do not silently reuse old cursors.
- **External commentary delivered.** Preserve token history and submission references. Use the application to reconcile invalid claims through same-ID updates and optional corrections. Review proposed correction counts. SQL deletion cannot recall messages already delivered to live-v3.

## 6. Restart and verify

1. Restart the normal API with the faulty rule disabled or fixed. Keep client traffic paused. Use the normal staged rebuild if needed. Start required workers with fresh sessions and reject stale writes.
2. Check the upstream synchronization target, required worker checkpoints, activation boundary and scoreboard. Compare selected verdicts, rankings and first solves with trusted inputs. Verify notes, overrides, edit batches and artifact references.
3. Test fresh internal feed replay and reconnection from a saved cursor. Check external commentary identities and corrections. Resume client traffic and queued edit ingestion. Monitor bytes and rows per rule, feed growth, disk headroom, query latency and worker lag.
4. Before re-enabling the faulty rule, run a bounded dry-run recomputation. Check the output size and a sample of corrections. If growth resumes, stop the writer. Record downtime, lost data, executed SQL and final generation.

In the standard site, `docker compose up -d --pull never api main` starts the core after checking PostgreSQL. Add optional services only after checking their builds and assignment safety. Verify `/health/ready`, `/api/v1/contests/<id>/status` and `/api/v1/contests/<id>/workers`. A dead owner may need explicit session replacement. A stale heartbeat never proves the old process has stopped.

## Disposable drill

Run `./gradlew :api:integrationTest --tests '*RecoveryTest' --tests '*AnalysisFeedTest'`. The tests use native processes and disposable PostgreSQL. They execute the two files above, reject a wrong contest, missing fallback, active target and incorrect counts, disconnect before commit and resume after the first 1,000 of 2,000 runaway results. A separate scenario retracts an erroneous claim via preview and apply, activates a replacement and removes the retired rule output. Both original and corrected broadcast records keep their ID and distinct tokens. A missing internal feed page fails replay. No journal repair is attempted.

The local recovery tests completed in under two seconds with about 1.7 TiB available on the host. This measures small fixtures on a developer machine. Measure full downtime, WAL capacity and free space again on the rehearsal server.

PostgreSQL references include [session activity](https://www.postgresql.org/docs/current/monitoring-stats.html), [relation sizes](https://www.postgresql.org/docs/current/functions-admin.html), [partition maintenance](https://www.postgresql.org/docs/current/ddl-partitioning.html) and [disk reclamation](https://www.postgresql.org/docs/current/routine-vacuuming.html).
