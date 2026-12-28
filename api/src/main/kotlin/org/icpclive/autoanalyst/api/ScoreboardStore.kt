package org.icpclive.autoanalyst.api

import kotlinx.serialization.json.Json
import org.icpclive.autoanalyst.model.v1.ContestMetadata
import org.icpclive.autoanalyst.model.v1.ContestUpdate
import org.icpclive.autoanalyst.model.v1.GenerationState
import org.icpclive.autoanalyst.model.v1.ProblemScore
import org.icpclive.autoanalyst.model.v1.Scoreboard
import org.icpclive.autoanalyst.model.v1.ScoreboardReceipt
import org.icpclive.autoanalyst.model.v1.ScoreboardWrite
import org.icpclive.autoanalyst.model.v1.Scoring
import org.jdbi.v3.core.Handle

internal class ScoreboardConflict : RuntimeException()
internal class InvalidScoreboard : RuntimeException()

internal fun Handle.scoredThrough(contest: String, generation: Long, session: String): Long = createQuery(
    """
    SELECT CAST(snapshot->>'throughSequence' AS bigint) FROM scoreboard
    WHERE contest_id = :contest AND generation_id = :generation AND session_id = :session
    """.trimIndent(),
).bind("contest", contest).bind("generation", generation).bind("session", session)
    .mapTo(Long::class.java).findOne().orElse(0L)

internal class ScoreboardStore(private val database: Database, private val contest: String) {
    private fun Handle.latest(id: Long) = createQuery(
        "SELECT session_id, snapshot FROM scoreboard WHERE contest_id = :contest AND generation_id = :id",
    ).bind("contest", contest).bind("id", id)
        .map { row, _ -> row.getString("session_id") to Json.decodeFromString<Scoreboard>(row.getString("snapshot")) }
        .findOne().orElse(null)

    suspend fun read(id: Long): Scoreboard? = database.transaction { it.latest(id)?.second }

    suspend fun write(id: Long, request: ScoreboardWrite): ScoreboardReceipt = database.transaction { handle ->
        val session = handle.currentSession(contest, request.workerId, request.sessionId)
        if (!session.scoreboard) throw WorkerConflict()
        // Serialize even the first insert against another delivery and generation retirement.
        val generation = handle.createQuery(
            "SELECT * FROM generation WHERE contest_id = :contest AND id = :id AND state IN ('staged', 'active') FOR UPDATE",
        ).bind("contest", contest).bind("id", id).map { row, _ -> row.generation() }.findOne().orElseThrow { ObsoleteGeneration() }
        val board = request.snapshot
        if (board.generationId != id || board.throughSequence !in 1..generation.throughSequence || board.revision !in 1..9007199254740991L) {
            throw InvalidScoreboard()
        }
        val receipt = ScoreboardReceipt(board.revision, board.throughSequence)
        val previous = handle.latest(id)
        if (previous != null) {
            val (owner, last) = previous
            if (owner == session.sessionId && board == last) return@transaction receipt
            if (board.revision <= last.revision || board.throughSequence < last.throughSequence) throw ScoreboardConflict()
        }

        val info = handle.createQuery(
            """
            SELECT payload FROM generation_event WHERE contest_id = :contest AND generation_id = :id
            AND submission_id IS NULL AND sequence <= :through ORDER BY sequence DESC LIMIT 1
            """.trimIndent(),
        ).bind("contest", contest).bind("id", id).bind("through", board.throughSequence)
            .map { row, _ -> Json.decodeFromString<ContestUpdate>(row.getString("payload")) as ContestMetadata }.one()
        if (!board.matches(info)) throw InvalidScoreboard()
        handle.createUpdate(
            """
            INSERT INTO scoreboard(contest_id, generation_id, session_id, snapshot)
            VALUES (:contest, :id, :session, CAST(:snapshot AS jsonb))
            ON CONFLICT (contest_id, generation_id) DO UPDATE
            SET session_id = excluded.session_id, snapshot = excluded.snapshot
            """.trimIndent(),
        ).bind("contest", contest).bind("id", id).bind("session", session.sessionId)
            .bind("snapshot", Json.encodeToString(board)).execute()
        if (generation.state == GenerationState.ACTIVE) AnalysisJournal(handle, contest).scoreboard(board)
        receipt
    }
}

// Check the resource shape at the claimed input position. Only Katalyzer scores attempts.
private fun Scoreboard.matches(info: ContestMetadata): Boolean {
    if (scoring != info.scoring || contestTimeMs !in 0..info.durationMs) return false
    val visible = info.visible()
    val teams = visible.teams.map { it.id }.toSet()
    val problems = visible.problems.map { it.id }
    if (rows.map { it.teamId }.toSet().size != rows.size || (info.showTeamsWithoutSubmissions && rows.size != teams.size)) return false
    return rows.all { row ->
        row.teamId in teams && row.rank in 0..rows.size && row.problems.map { it.problemId } == problems &&
            row.problems.all {
                it.pendingAttempts >= 0 && when (it) {
                    is ProblemScore.Icpc -> scoring == Scoring.ICPC && it.wrongAttempts >= 0
                    is ProblemScore.Ioi -> scoring == Scoring.IOI && it.totalAttempts >= it.pendingAttempts
                }
            }
    }
}
