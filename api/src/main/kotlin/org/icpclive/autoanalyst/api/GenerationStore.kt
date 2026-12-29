package org.icpclive.autoanalyst.api

import kotlinx.serialization.json.Json
import org.icpclive.autoanalyst.config.installedRelease
import org.icpclive.autoanalyst.model.ApiRelease
import org.icpclive.autoanalyst.model.ContestStatus
import org.icpclive.autoanalyst.model.OperationsStatus
import org.icpclive.autoanalyst.model.v1.ContestMetadata
import org.icpclive.autoanalyst.model.v1.ContestUpdate
import org.icpclive.autoanalyst.model.v1.Generation
import org.icpclive.autoanalyst.model.v1.GenerationState
import org.icpclive.autoanalyst.model.v1.Run
import org.icpclive.autoanalyst.model.v1.WorkerFrame
import org.jdbi.v3.core.Handle
import java.sql.ResultSet
import kotlin.time.toKotlinInstant

private const val PAGE_SIZE = 128

private val Generation.ingestedSequence get() = throughSequence + bufferedCount

internal fun ResultSet.generation() = Generation(
    getLong("id"),
    GenerationState.valueOf(getString("state").uppercase()),
    getLong("through_sequence"),
    getLong("boundary_sequence"),
    getLong("ingested_sequence") - getLong("through_sequence"),
)

// Discovery and all generation-bound writers select the same target. While
// rebuilding, the active generation is a read-only fallback for contest data.
internal fun Handle.workerTarget(contest: String, exclusive: Boolean = false): Generation? {
    val lock = if (exclusive) "UPDATE" else "SHARE"
    return createQuery(
        "SELECT * FROM generation WHERE contest_id = :contest AND state IN ('staged', 'active') ORDER BY id DESC LIMIT 1 FOR $lock",
    ).bind("contest", contest).map { row, _ -> row.generation() }.findOne().orElse(null)
}

internal fun Handle.requireTarget(contest: String, id: Long, exclusive: Boolean = false) = workerTarget(contest, exclusive)?.takeIf { it.id == id } ?: throw ObsoleteGeneration()

internal class GenerationStore(
    private val database: Database,
    private val contestId: String,
    private val tuning: Tuning = Tuning(),
    private val rebuild: Boolean = false,
) {
    val progress = Progress()

    suspend fun status(): ContestStatus {
        val sync = progress.status()
        val release = installedRelease?.let { ApiRelease(it.application, it.configuration, it.liveV3) }
        val unavailable = ContestStatus(contestId, false, sync, historyRestricted = progress.historyRestricted, release = release)
        if (!database.available()) return unavailable
        return try {
            database.transaction { handle ->
                // One snapshot across cutover. Only expose the active scoreboard.
                handle.createQuery(
                    """
                    SELECT staged.*, active.id AS active_id, active.through_sequence AS active_head,
                        board.snapshot->>'revision' AS revision, board.snapshot->>'throughSequence' AS scored,
                        sources.*, batch.batch_id, batch.recorded_at,
                        (SELECT COALESCE(sum(octet_length(content)), 0) FROM source_artifact WHERE contest_id = :contest) AS bytes
                    FROM (SELECT count(*) FILTER (WHERE status = 'DOWNLOADING') AS downloading,
                                 count(*) FILTER (WHERE status = 'FAILED') AS failed
                          FROM submission_source WHERE contest_id = :contest) sources
                    LEFT JOIN generation active ON active.contest_id = :contest AND active.state = 'active'
                    LEFT JOIN generation staged ON staged.contest_id = :contest AND staged.state = 'staged'
                    LEFT JOIN scoreboard board ON board.contest_id = :contest AND board.generation_id = active.id
                    LEFT JOIN (SELECT batch_id, recorded_at FROM edit_batch WHERE contest_id = :contest
                               ORDER BY recorded_at DESC, batch_id DESC LIMIT 1) batch ON true
                    """.trimIndent(),
                ).bind("contest", contestId).map { row, _ ->
                    val active = row.getString("active_id")?.toLong()
                    val staged = row.getString("id")?.let { row.generation() }
                    val operations = if (active == null && staged == null) {
                        null
                    } else {
                        OperationsStatus(
                            row.getString("active_head")?.toLong(),
                            row.getString("revision")?.toLong(),
                            row.getString("scored")?.toLong(),
                            row.getLong("downloading"),
                            row.getLong("failed"),
                            row.getLong("bytes"),
                            row.getString("batch_id"),
                            row.getTimestamp("recorded_at")?.toInstant()?.toKotlinInstant(),
                        )
                    }
                    ContestStatus(contestId, true, sync, active, staged, progress.historyRestricted, operations, release)
                }.one()
            }
        } catch (_: org.jdbi.v3.core.ConnectionException) {
            unavailable
        }
    }

    suspend fun generations(): List<Generation> = database.transaction { handle ->
        handle.createQuery("SELECT * FROM generation WHERE contest_id = :contest ORDER BY id DESC")
            .bind("contest", contestId)
            .map { row, _ -> row.generation() }.list()
    }

    suspend fun generation(id: Long): Generation? = database.transaction { handle ->
        handle.createQuery("SELECT * FROM generation WHERE contest_id = :contest AND id = :id")
            .bind("contest", contestId).bind("id", id)
            .map { row, _ -> row.generation() }.findOne().orElse(null)
    }

    // There is exactly one writer transaction per finite reconstruction. Readers
    // see the old candidate or the new complete prefix, never a partial import.
    suspend fun stage(observations: List<Observation>, thawed: Boolean = observations.any { it.thawed }): Generation = database.transaction { handle ->
        val events = normalize(observations)
        handle.execute("INSERT INTO contest(id) VALUES (?) ON CONFLICT DO NOTHING", contestId)
        handle.createQuery("SELECT id FROM contest WHERE id = :contest FOR UPDATE")
            .bind("contest", contestId).mapTo(String::class.java).one()

        // A stricter freeze cannot be enforced by just filtering new events.
        // An immutable replay can still contain a previously visible verdict.
        val freeze = events.mapNotNull { (it.data as? ContestMetadata)?.freezeTimeMs }.minOrNull()
        progress.historyRestricted = !thawed && freeze != null && handle.createQuery(
            """
            SELECT EXISTS (SELECT 1 FROM analysis_event WHERE contest_id = :contest
                AND payload->>'type' = 'submission' AND (payload->'data'->>'contestTimeMs')::bigint >= :freeze
                AND (payload->'data'->'result'->>'type' <> 'pending' OR payload->'data'->>'testedTimeMs' IS NOT NULL))
            """.trimIndent(),
        ).bind("contest", contestId).bind("freeze", freeze).mapTo(Boolean::class.java).one()
        if (progress.historyRestricted) log.warn("history_restricted_by_freeze")

        val previous = handle.createQuery("SELECT * FROM generation WHERE contest_id = :contest AND state IN ('staged', 'active') ORDER BY id DESC LIMIT 1 FOR UPDATE")
            .bind("contest", contestId)
            .map { row, _ -> row.generation() to row.getString("tuning_hash") }.findOne().orElse(null)
        if (previous != null) {
            if (!rebuild && previous.second == tuning.hash && matches(handle, previous.first, events)) return@transaction previous.first
            if (previous.first.state == GenerationState.STAGED) {
                handle.execute("UPDATE generation SET state = 'aborted' WHERE contest_id = ? AND id = ?", contestId, previous.first.id)
            }
        }
        val generation = handle.createQuery(
            "INSERT INTO generation(contest_id, state, boundary_sequence, ingested_sequence, tuning, tuning_hash) VALUES (:contest, 'staged', :size, :size, CAST(:tuning AS jsonb), :hash) RETURNING *",
        ).bind("contest", contestId).bind("size", events.size)
            .bind("tuning", tuning.json).bind("hash", tuning.hash).map { row, _ -> row.generation() }.one()

        insert(handle, generation.id, 0, events)
        generation
    }.also { progress.targetId = it.id }

    // Fence each append on both generation identity and the expected log head.
    suspend fun append(generation: Generation, changes: List<Observation>): Generation {
        if (changes.isEmpty()) return generation
        return database.transaction { handle ->
            // The ingestion coroutine can still hold a staged object when
            // activation wins the race. Inspect the locked database row.
            val current = handle.requireTarget(contestId, generation.id, exclusive = true)
            val journal = AnalysisJournal(handle, contestId)
            val ids = changes.mapNotNull { (it.data as? Run)?.id }.takeIf { it.size == changes.size }?.toSet()
            val before = if (current.state == GenerationState.ACTIVE) journal.snapshot(current, ids) else null
            val updated = handle.createQuery(
                """
                UPDATE generation SET ingested_sequence = ingested_sequence + :size
                WHERE contest_id = :contest AND id = :id AND state IN ('staged', 'active')
                  AND ingested_sequence = :head AND tuning_hash = :hash
                RETURNING *
                """.trimIndent(),
            ).bind("contest", contestId).bind("id", generation.id).bind("size", changes.size)
                .bind("head", generation.ingestedSequence).bind("hash", tuning.hash)
                .map { row, _ -> row.generation() }.one()
            insert(handle, generation.id, generation.ingestedSequence, changes)
            if (before != null) journal.changed(before, journal.snapshot(updated, ids))
            updated
        }
    }

    private fun insert(handle: Handle, id: Long, head: Long, events: List<Observation>) {
        for (chunk in events.asSequence().withIndex().chunked(PAGE_SIZE)) {
            val batch = handle.prepareBatch(
                """
                INSERT INTO generation_event
                    (contest_id, generation_id, sequence, submission_id, contest_time_ms, recorded_at, payload, original_metadata)
                VALUES (:contest, :generation, :sequence, :submission, :time, :observed, CAST(:payload AS jsonb), CAST(:original AS jsonb))
                """.trimIndent(),
            )
            for ((index, event) in chunk) {
                val run = event.data as? Run
                batch.bind("contest", contestId).bind("generation", id).bind("sequence", head + index + 1)
                    .bind("submission", run?.id).bind("time", run?.contestTimeMs)
                    .bind("original", event.original?.let { Json.encodeToString<ContestUpdate>(it) })
                    .bind("observed", event.recordedAt).bind("payload", Json.encodeToString(event.data)).add()
            }
            batch.execute()
        }
    }

    private fun matches(handle: Handle, generation: Generation, events: List<Observation>): Boolean {
        if (generation.ingestedSequence != events.size.toLong()) return false
        val full = generation.copy(throughSequence = generation.ingestedSequence, bufferedCount = 0)
        var cursor = 0L
        while (cursor < full.throughSequence) {
            for (frame in page(handle, full, cursor)) {
                if (frame.data != events[cursor.toInt()].data || frame.original != events[cursor.toInt()].original) return false
                cursor = frame.sequence
            }
        }
        return true
    }

    suspend fun page(generation: Generation, after: Long): List<WorkerFrame.Update> = database.transaction { page(it, generation, after).map { row -> WorkerFrame.Update(row.sequence, row.data) } }

    private data class Entry(val sequence: Long, val data: ContestUpdate, val original: ContestUpdate?)

    private fun page(handle: Handle, generation: Generation, after: Long): List<Entry> {
        val frames = handle.createQuery(
            """
            SELECT sequence, payload, original_metadata FROM generation_event
            WHERE contest_id = :contest AND generation_id = :generation AND sequence > :after AND sequence <= :end
            ORDER BY sequence LIMIT :limit
            """.trimIndent(),
        ).bind("contest", contestId).bind("generation", generation.id)
            .bind("after", after).bind("end", generation.throughSequence).bind("limit", PAGE_SIZE)
            .map { row, _ ->
                Entry(row.getLong("sequence"), Json.decodeFromString<ContestUpdate>(row.getString("payload")), row.getString("original_metadata")?.let { Json.decodeFromString<ContestUpdate>(it) })
            }.list()
        check(frames.size.toLong() == minOf(generation.throughSequence - after, PAGE_SIZE.toLong()))
        frames.forEachIndexed { index, frame -> check(frame.sequence == after + index + 1) }
        return frames
    }
}
