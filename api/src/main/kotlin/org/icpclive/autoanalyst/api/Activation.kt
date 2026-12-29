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
        val owners = handle.createQuery(
            """
            SELECT *, last_heartbeat_at >= clock_timestamp() - :timeout * interval '1 millisecond' AS fresh
            FROM worker_session WHERE contest_id = :contest AND closed_at IS NULL
            ORDER BY worker_id FOR UPDATE
            """.trimIndent(),
        ).bind("contest", contest).bind("timeout", heartbeatTimeout.toMillis())
            .map { row, _ -> row.session() to row.getBoolean("fresh") }.list()
        val fresh = owners.filter { it.second }.map { it.first }
        val generation = handle.workerTarget(contest, exclusive = true) ?: return@transaction null
        if (generation.state == GenerationState.ACTIVE) return@transaction generation

        val boundary = generation.boundarySequence
        val owner = fresh.singleOrNull { it.scoreboard } ?: return@transaction null
        if (handle.scoredThrough(contest, generation.id, owner.sessionId) != boundary) return@transaction null
        val completed = owners.map { it.first }.filter {
            handle.progress(contest, generation.id, boundary, it).committedThrough == boundary
        }
        val readyWorkers = completed.filter { it in fresh }.map { it.workerId }
        if (!readyWorkers.containsAll(requiredWorkers)) return@transaction null

        // Retiring first locks out active-view writes, including notes. Any
        // in-flight note commits before we take the commentary journal lock.
        val replaced = handle.execute("UPDATE generation SET state = 'retired' WHERE contest_id = ? AND state = 'active'", contest)
        handle.execute("INSERT INTO commentary_stream(contest_id) VALUES (?) ON CONFLICT DO NOTHING", contest)
        Reconciliation(handle, contest, generation).boundary(
            completed.flatMap { it.rules },
            replacement = replaced == 1,
            partial = owners.map { it.first }.filterNot { it in completed }.flatMap { it.rules },
        )

        // through_sequence advances to the ingested head in this same commit.
        val active = handle.createQuery("UPDATE generation SET state = 'active' WHERE contest_id = :contest AND id = :id RETURNING *")
            .bind("contest", contest).bind("id", generation.id).map { row, _ -> row.generation() }.one()
        AnalysisJournal(handle, contest).activate(active)
        active
    }
}
