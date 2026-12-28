package org.icpclive.autoanalyst.api

import kotlinx.coroutines.delay
import kotlinx.serialization.json.Json
import org.icpclive.autoanalyst.model.v1.AnalysisFrame
import org.icpclive.autoanalyst.model.v1.ContestState
import org.icpclive.autoanalyst.model.v1.Generation
import org.icpclive.autoanalyst.model.v1.Invalidation
import org.icpclive.autoanalyst.model.v1.Run
import org.icpclive.autoanalyst.model.v1.Scoreboard
import org.jdbi.v3.core.Handle
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource

private const val PAGE_SIZE = 128

// The counter is the last lock taken by a writer. Allocate and insert on the
// caller's handle so a later writer cannot publish past an uncommitted change.
internal class AnalysisJournal(private val handle: Handle, private val contest: String) {
    private fun append(events: List<(Long) -> AnalysisFrame.Event>) {
        val head = handle.createQuery(
            """
            UPDATE analysis_stream SET through_sequence = through_sequence + :count
            WHERE contest_id = :contest RETURNING through_sequence
            """.trimIndent(),
        ).bind("contest", contest).bind("count", events.size).mapTo(Long::class.java).one()
        var sequence = head - events.size
        for (chunk in events.chunked(PAGE_SIZE)) {
            val batch = handle.prepareBatch(
                "INSERT INTO analysis_event(contest_id, sequence, payload) VALUES (:contest, :seq, CAST(:payload AS jsonb))",
            )
            for (event in chunk) {
                val frame = event(++sequence)
                batch.bind("contest", contest).bind("seq", sequence)
                    .bind("payload", Json.encodeToString<AnalysisFrame>(frame)).add()
            }
            batch.execute()
        }
    }

    fun record(event: (Long) -> AnalysisFrame.Event) = append(listOf(event))

    fun workersChanged() {
        // Registration and replay can run before any contest is visible.
        val active = handle.createQuery("SELECT EXISTS (SELECT 1 FROM analysis_stream WHERE contest_id = :contest)")
            .bind("contest", contest).mapTo(Boolean::class.java).one()
        if (active) record { AnalysisFrame.Workers(it, Invalidation.INVALIDATE) }
    }

    fun scoreboard(board: Scoreboard) = record {
        AnalysisFrame.Standings(it, board.generationId, board.revision, board.throughSequence, Invalidation.INVALIDATE)
    }

    fun activate(generation: Generation) {
        handle.execute("INSERT INTO analysis_stream(contest_id) VALUES (?) ON CONFLICT DO NOTHING", contest)
        val view = ActiveContest.View(handle, contest, generation)
        val state = view.state()
        val runs = view.submissions()
        val messages = view.commentary().list(includeRetracted = true)
        append(
            buildList {
                add { AnalysisFrame.Activated(it, generation.id) }
                add { AnalysisFrame.State(it, state) }
                for (run in runs) add { AnalysisFrame.Submission(it, run) }
                for (message in messages) add { AnalysisFrame.Revision(it, message) }
            },
        )
        scoreboard(view.scoreboard())
        record { AnalysisFrame.Workers(it, Invalidation.INVALIDATE) }
    }

    // Metadata can change the visibility of runs without a run event. Compare
    // the entire visible collection in that case and only affected IDs otherwise.
    fun snapshot(generation: Generation, ids: Set<String>?): VisibleInputs {
        val view = ActiveContest.View(handle, contest, generation)
        return VisibleInputs(view.state(), view.submissions(ids).associateBy { it.id })
    }

    fun changed(before: VisibleInputs, after: VisibleInputs) {
        append(
            buildList {
                if (before.state.contest == after.state.contest) {
                    add { AnalysisFrame.Head(it, after.state.generation) }
                } else {
                    add { AnalysisFrame.State(it, after.state) }
                }
                for (id in before.runs.keys - after.runs.keys) add { AnalysisFrame.Removed(it, id) }
                for ((id, run) in after.runs) {
                    if (before.runs[id] != run) add { AnalysisFrame.Submission(it, run) }
                }
            },
        )
    }
}

internal data class VisibleInputs(val state: ContestState, val runs: Map<String, Run>)

internal class AnalysisFeed(private val database: Database, private val contest: String) {
    suspend fun head(): Long? = database.transaction { handle ->
        handle.createQuery("SELECT through_sequence FROM analysis_stream WHERE contest_id = :contest")
            .bind("contest", contest).mapTo(Long::class.javaObjectType).findOne().orElse(null)
    }

    private suspend fun page(after: Long, through: Long) = database.transaction { handle ->
        val rows = handle.createQuery(
            """
            SELECT sequence, payload FROM analysis_event
            WHERE contest_id = :contest AND sequence > :after AND sequence <= :through
            ORDER BY sequence LIMIT :limit
            """.trimIndent(),
        ).bind("contest", contest).bind("after", after).bind("through", through).bind("limit", PAGE_SIZE)
            .map { row, _ -> row.getLong(1) to row.getString(2) }.list()
        check(rows.size.toLong() == minOf(through - after, PAGE_SIZE.toLong())) { "Missing analysis history" }
        rows.forEachIndexed { index, row -> check(row.first == after + index + 1) { "Analysis sequence gap" } }
        rows
    }

    // A page owns a short read transaction. Never hold a connection while
    // waiting for a socket, an idle contest, or the next batch of changes.
    suspend fun stream(after: Long, boundary: Long, send: suspend (String) -> Unit) {
        var cursor = after
        suspend fun drain(through: Long) {
            check(through >= cursor) { "Analysis cursor moved backwards" }
            while (cursor < through) {
                val rows = page(cursor, through)
                send(rows.joinToString(separator = "") { it.second + "\n" })
                cursor = rows.last().first
            }
        }
        drain(boundary)
        send(Json.encodeToString<AnalysisFrame>(AnalysisFrame.SyncComplete(boundary)) + "\n")
        var idle = TimeSource.Monotonic.markNow()
        while (true) {
            val through = checkNotNull(head())
            if (through == cursor) {
                if (idle.elapsedNow() >= 10.seconds) {
                    send("\n")
                    idle = TimeSource.Monotonic.markNow()
                }
                delay(250)
            } else {
                drain(through)
                idle = TimeSource.Monotonic.markNow()
            }
        }
    }
}
