package org.icpclive.autoanalyst.api

import kotlinx.serialization.json.Json
import org.icpclive.autoanalyst.model.v1.WorkerDirectory
import org.icpclive.autoanalyst.model.v1.WorkerHeartbeat
import org.icpclive.autoanalyst.model.v1.WorkerRegistration
import org.icpclive.autoanalyst.model.v1.WorkerSession
import org.jdbi.v3.core.Handle
import java.sql.ResultSet
import java.util.UUID
import kotlin.time.toKotlinInstant

internal class WorkerConflict : RuntimeException()
internal class InvalidWorkerRequest : RuntimeException()
internal class ObsoleteGeneration : RuntimeException()

private fun ResultSet.registration() = Json.decodeFromString<WorkerRegistration>(getString("registration"))

internal fun ResultSet.session(): WorkerSession {
    val assignment = registration()
    return WorkerSession(
        getString("session_id"),
        assignment.workerId,
        assignment.scoreboard,
        assignment.rules,
        getTimestamp("last_heartbeat_at").toInstant().toKotlinInstant(),
        getLong("generation_id").takeUnless { wasNull() },
        getLong("received_through"),
    )
}

// Hold the session lock until the write commits so replacement cannot race an authorized writer.
internal fun Handle.currentSession(contestId: String, worker: String, session: String): WorkerSession = createQuery(
    """
        SELECT * FROM worker_session
        WHERE contest_id = :contest AND worker_id = :worker AND session_id = :session AND closed_at IS NULL
        FOR UPDATE
    """.trimIndent(),
).bind("contest", contestId).bind("worker", worker).bind("session", session)
    .map { row, _ -> row.session() }.findOne().orElseThrow { WorkerConflict() }

internal class WorkerStore(private val database: Database, private val contestId: String, private val requiredWorkers: List<String>) {
    private fun sessions(handle: Handle) = handle.createQuery(
        "SELECT * FROM worker_session WHERE contest_id = :contest AND closed_at IS NULL ORDER BY worker_id",
    ).bind("contest", contestId).map { row, _ -> row.session() }.list()

    suspend fun directory(includeProgress: Boolean = true) = database.transaction { handle ->
        val current = sessions(handle)
        val generation = if (includeProgress) {
            handle.createQuery("SELECT id, through_sequence FROM generation WHERE contest_id = :contest AND state IN ('staged', 'active')")
                .bind("contest", contestId).map { row, _ -> row.getLong(1) to row.getLong(2) }.findOne().orElse(null)
        } else {
            null
        }
        WorkerDirectory(
            requiredWorkers,
            current.map { session ->
                if (generation == null) session else session.copy(progress = handle.progress(contestId, generation.first, generation.second, session))
            },
        )
    }

    private fun lockContest(handle: Handle) {
        handle.createQuery("SELECT id FROM contest WHERE id = :contest FOR UPDATE")
            .bind("contest", contestId).mapTo(String::class.java).findOne().orElseThrow { WorkerConflict() }
    }

    // Serialize assignment changes with each other and generation replacement.
    // Checking the entire (small) list also covers rules without a current owner.
    suspend fun register(request: WorkerRegistration): WorkerSession = database.transaction { handle ->
        if (!request.valid()) throw InvalidWorkerRequest()
        handle.execute("INSERT INTO contest(id) VALUES (?) ON CONFLICT DO NOTHING", contestId)
        lockContest(handle)

        val retry = handle.createQuery(
            "SELECT * FROM worker_session WHERE contest_id = :contest AND registration->>'registrationId' = :id",
        ).bind("contest", contestId).bind("id", request.registrationId).map { row, _ ->
            if (row.getTimestamp("closed_at") != null || row.registration() != request) throw WorkerConflict()
            row.session()
        }.findOne()
        if (retry.isPresent) return@transaction retry.get()

        val current = sessions(handle)
        val replaced = request.replaceSessionId
        if (replaced != null && current.none { it.sessionId == replaced }) throw WorkerConflict()
        val ids = request.rules.map { it.ruleId }.toSet()
        for (owner in current) {
            if (owner.sessionId == replaced) continue
            if (owner.workerId == request.workerId || (owner.scoreboard && request.scoreboard) || owner.rules.any { it.ruleId in ids }) {
                throw WorkerConflict()
            }
        }
        if (replaced != null) close(handle, replaced)
        val registered = handle.createQuery(
            """
            INSERT INTO worker_session(contest_id, session_id, worker_id, registration)
            VALUES (:contest, :session, :worker, CAST(:registration AS jsonb)) RETURNING *
            """.trimIndent(),
        ).bind("contest", contestId).bind("session", UUID.randomUUID().toString())
            .bind("worker", request.workerId).bind("registration", Json.encodeToString(request))
            .map { row, _ -> row.session() }.one()
        AnalysisJournal(handle, contestId).workersChanged()
        registered
    }

    private fun close(handle: Handle, session: String): Int = handle.execute("UPDATE worker_session SET closed_at = clock_timestamp() WHERE contest_id = ? AND session_id = ? AND closed_at IS NULL", contestId, session)

    suspend fun release(worker: String, session: String) = database.transaction { handle ->
        lockContest(handle)
        val previous = handle.createQuery(
            "SELECT * FROM worker_session WHERE contest_id = :contest AND worker_id = :worker AND session_id = :session",
        ).bind("contest", contestId).bind("worker", worker).bind("session", session)
            .map { row, _ -> row.session() }.findOne().orElseThrow { WorkerConflict() }
        if (close(handle, session) == 1) AnalysisJournal(handle, contestId).workersChanged()
        previous
    }

    suspend fun heartbeat(worker: String, request: WorkerHeartbeat): WorkerSession = database.transaction { handle ->
        val current = handle.currentSession(contestId, worker, request.sessionId)
        val generation = request.generationId
        val through = request.receivedThrough
        if (generation == null) {
            if (through != 0L) throw InvalidWorkerRequest()
        } else {
            val head = handle.createQuery(
                "SELECT through_sequence FROM generation WHERE contest_id = :contest AND id = :generation AND state IN ('staged', 'active') FOR SHARE",
            ).bind("contest", contestId).bind("generation", generation).mapTo(Long::class.java)
                .findOne().orElseThrow { ObsoleteGeneration() }
            if (through !in 0..head) throw InvalidWorkerRequest()
        }
        // A delayed retry can report an older position in this generation.
        val progress = if (generation == null || generation == current.generationId) maxOf(current.receivedThrough, through) else through
        val updated = handle.createQuery(
            """
            UPDATE worker_session SET last_heartbeat_at = clock_timestamp(), generation_id = :generation, received_through = :progress
            WHERE contest_id = :contest AND session_id = :session RETURNING *
            """.trimIndent(),
        ).bind("contest", contestId).bind("session", request.sessionId)
            .bind("generation", generation ?: current.generationId).bind("progress", progress)
            .map { row, _ -> row.session() }.one()
        if (updated.generationId != current.generationId || updated.receivedThrough != current.receivedThrough) {
            AnalysisJournal(handle, contestId).workersChanged()
        }
        updated
    }
}
