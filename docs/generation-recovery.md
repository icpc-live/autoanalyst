# AutoAnalyst runbook — runaway rule or oversized generation

**Status** — Companion to the [AutoAnalyst v3 design](autoanalyst-api-design.md#retention-and-recovery). An operator or AI agent uses ordinary `psql` commands during downtime. AutoAnalyst handles replay, recomputation and commentary reconciliation on restart. The legacy MySQL schema has no generations. Validate any destructive SQL against the deployed PostgreSQL schema in a disposable recovery drill before use.

## 1. Stop growth and preserve the recovery path

1. Stop the suspected worker and any recomputation jobs. Suspend their automatic restarts. Disable the faulty rule or pin a known-good build in the configuration that will be used on restart.
2. Stop AutoAnalyst and the other writers. Pause external traffic. Continue Git capture separately if the collector can retain unacknowledged batches. Record the last accepted batch, each affected generation's last committed AutoAnalyst sequence and any collection gap. The live-v3 flow may expose no upstream cursor.
3. Check free space on the data and write-ahead log (WAL) volumes. Restore headroom before further writes if either is near exhaustion. Never delete PostgreSQL files by hand.
4. Verify a restorable backup or snapshot on independent storage. Save a bounded sample of the faulty output, input sequences and rule version. Do not fill the affected disk with a second copy of the database.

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

## 3. Choose the smallest repair

| Finding | Action |
|---|---|
| Unpromoted job grew | Discard that job's staged output and record the job as aborted. |
| One rule grew and the input log is intact | Remove only the identified faulty outputs after preserving externally referenced identities and dependencies. Use a corrected, scoped recomputation for affected subjects. Check whether the worker checkpoint also covers healthy rules. |
| Disposable staging or retired generation | Verify its dependencies, then remove its private data. Leave the active pointer unchanged. |
| Active generation affected | Keep traffic offline. Verify a fallback generation or restore source first. Use a transaction to move the active pointer and associated state consistently with the deployed schema. If no valid fallback exists, restore or rebuild from preserved inputs before removing the only recoverable copy. |
| Shared feed grew | Follow section 5. Purging a generation alone may have little effect. |

A previous generation can be stale. Upstream reconstruction can omit intermediate transitions. Prefer retained input history when available. If restoring a backup, account for later analyst notes, edits and externally delivered commentary before reopening.

## 4. Prepare and execute scoped SQL

1. Write a short incident-specific SQL file and a separate read-only preview. For each change, use the same predicates in the preview and the write. Include the contest and generation and, where applicable, the rule, version and job. Inspect sample IDs and counts. Check that no other contest, active generation or healthy rule shares the target.
2. Preserve human notes, edits, mapping intervals and overrides, referenced artifacts, external commentary IDs, original `enteredFeedAt` values, feed tokens and sequence high-water marks. Record the removed generation ID, tuning revision and reason. Never recycle identifiers.
3. Recheck the active pointer and target inside the write transaction. Use explicit abort conditions for mismatched identities, changed row counts and unexpected references. Roll back on mismatch. Avoid broad cascades. Never use a destructive operation followed by rollback as a disk-space preview.
4. If a verified partition contains only disposable data, dropping it can reclaim space quickly. Detaching alone retains its bytes. For shared tables, use bounded transactions in dependency order, record completed key ranges and monitor WAL and free space. A purge can resume from the last committed range.
5. Repeat the size checks and check filesystem free space. Ordinary vacuum typically makes space reusable within PostgreSQL. `VACUUM FULL` requires a table rewrite, extra disk space and exclusive access.

## 5. Protect feed continuity

- **Shared logs intact.** Preserve cursors. Use normal AutoAnalyst reconciliation to emit corrections and invalidations. Check whether replay would still deliver excessive or invalid payloads.
- **Internal analysis feed oversized.** Avoid cutting holes in the log. If space permits, keep it and restore service from a verified consistent state. If pruning is unavoidable, use tested application serialization and replay code to rebuild a complete baseline and verify client resynchronization before switching. Without a supported cursor reset and replay procedure, provision capacity or restore a consistent backup. Do not silently reuse old cursors.
- **External commentary delivered.** Preserve token history and submission references. Use the application to reconcile invalid claims through same-ID updates and optional corrections. Review proposed correction counts. SQL deletion cannot recall messages already delivered to live-v3.

## 6. Restart and verify

1. Restart the normal API with the faulty rule disabled or fixed. Keep client traffic paused. Use the normal staged rebuild if needed. Start required workers with fresh sessions and reject stale writes.
2. Check the upstream synchronization target, required worker checkpoints, activation boundary and scoreboard. Compare selected verdicts, rankings and first solves with trusted inputs. Verify notes, overrides, edit batches and artifact references.
3. Test fresh internal feed replay and reconnection from a saved cursor. Check external commentary identities and corrections. Resume client traffic and queued edit ingestion. Monitor bytes and rows per rule, feed growth, disk headroom, query latency and worker lag.
4. Before re-enabling the faulty rule, run a bounded dry-run recomputation. Check the output size and a sample of corrections. If growth resumes, stop the writer. Record downtime, lost data, executed SQL and final generation.

## Recovery drill before production

On a disposable PostgreSQL contest, test a runaway staging job, a bad active generation and a contaminated shared feed. Exercise interrupted cleanup, a missing fallback and a wrong-contest preview. Record the deployment's stop and restart commands, tested schema-specific SQL, measured recovery time and disk headroom here.

PostgreSQL references include [session activity](https://www.postgresql.org/docs/current/monitoring-stats.html), [relation sizes](https://www.postgresql.org/docs/current/functions-admin.html), [partition maintenance](https://www.postgresql.org/docs/current/ddl-partitioning.html) and [disk reclamation](https://www.postgresql.org/docs/current/routine-vacuuming.html).
