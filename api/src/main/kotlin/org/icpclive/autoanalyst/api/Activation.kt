package org.icpclive.autoanalyst.api

import kotlinx.coroutines.delay
import org.icpclive.autoanalyst.model.v1.Generation
import org.icpclive.autoanalyst.model.v1.GenerationState
import org.jdbi.v3.core.ConnectionException
import java.time.Duration

internal class Activation(
    private val database: Database,
    private val contest: String,
    private val requiredWorkers: List<String>,
    private val heartbeatTimeout: Duration,
) {
    suspend fun awaitActive(progress: Progress) {
        while (true) {
            if (progress.ready) {
                val generation = try {
                    tryActivate()
                } catch (_: ConnectionException) {
                    log.warn("activation_database_unavailable")
                    null
                }
                if (generation != null) {
                    log.atInfo().addKeyValue("generation", generation.id)
                        .addKeyValue("boundarySequence", generation.boundarySequence)
                        .addKeyValue("throughSequence", generation.throughSequence).log("generation_active")
                    return
                }
            }
            delay(250)
        }
    }

    suspend fun tryActivate(): Generation? = database.transaction { handle ->
        // Match registration and writer lock order. No ownership change, completion
        // or append can invalidate the decision between the checks and the commit.
        handle.createQuery("SELECT id FROM contest WHERE id = :contest FOR UPDATE")
            .bind("contest", contest).mapTo(String::class.java).findOne()
        val sessions = handle.createQuery(
            """
            SELECT * FROM worker_session WHERE contest_id = :contest AND closed_at IS NULL
            AND last_heartbeat_at >= clock_timestamp() - :timeout * interval '1 millisecond'
            ORDER BY worker_id FOR UPDATE
            """.trimIndent(),
        ).bind("contest", contest).bind("timeout", heartbeatTimeout.toMillis())
            .map { row, _ -> row.session() }.list()
        val generation = handle.createQuery(
            "SELECT * FROM generation WHERE contest_id = :contest AND state IN ('staged', 'active') FOR UPDATE",
        ).bind("contest", contest).map { row, _ -> row.generation() }.findOne().orElse(null) ?: return@transaction null
        if (generation.state == GenerationState.ACTIVE) return@transaction generation

        val boundary = generation.boundarySequence
        val owner = sessions.singleOrNull { it.scoreboard } ?: return@transaction null
        if (handle.scoredThrough(contest, generation.id, owner.sessionId) != boundary) return@transaction null
        for (worker in requiredWorkers) {
            val session = sessions.singleOrNull { it.workerId == worker } ?: return@transaction null
            if (handle.progress(contest, generation.id, boundary, session).committedThrough != boundary) return@transaction null
        }

        // through_sequence advances to the ingested head in this same commit.
        handle.createQuery("UPDATE generation SET state = 'active' WHERE contest_id = :contest AND id = :id RETURNING *")
            .bind("contest", contest).bind("id", generation.id).map { row, _ -> row.generation() }.one()
    }
}
