package org.icpclive.autoanalyst.api

import kotlinx.serialization.json.Json
import org.icpclive.autoanalyst.model.v1.AnalysisHistory
import org.icpclive.autoanalyst.model.v1.AnalysisHistoryRequest
import org.icpclive.autoanalyst.model.v1.AnalysisOutcome
import org.icpclive.autoanalyst.model.v1.AnalysisWrite
import org.icpclive.autoanalyst.model.v1.CheckpointWrite
import org.icpclive.autoanalyst.model.v1.GenerationState
import org.icpclive.autoanalyst.model.v1.ResultRef
import org.icpclive.autoanalyst.model.v1.ReusableResult
import org.icpclive.autoanalyst.model.v1.RuleAssignment
import org.icpclive.autoanalyst.model.v1.RuleCompletion
import org.icpclive.autoanalyst.model.v1.SequenceRange
import org.icpclive.autoanalyst.model.v1.WorkerProgress
import org.icpclive.autoanalyst.model.v1.WorkerSession
import org.jdbi.v3.core.Handle
import java.security.MessageDigest

internal class InputAdvanced : RuntimeException()
internal class AnalysisConflict : RuntimeException()
internal class IncompleteWork : RuntimeException()

// A replacement inherits progress only for the same worker and effective responsibilities.
private fun WorkerSession.assignment(): String {
    val canonical = Json.encodeToString(rules.sortedBy { it.ruleId })
    return "$scoreboard:" + MessageDigest.getInstance("SHA-256").digest(canonical.encodeToByteArray()).toHexString()
}

internal fun Handle.progress(contest: String, generation: Long, head: Long, session: WorkerSession): WorkerProgress {
    val gaps = createQuery(
        """
        SELECT lower(gap), upper(gap) - 1
        FROM unnest(int8multirange(int8range(1, :head, '[]')) - COALESCE((
            SELECT completed FROM worker_progress
            WHERE contest_id = :contest AND generation_id = :generation AND worker_id = :worker AND assignment = :assignment
        ), '{}'::int8multirange)) AS gap ORDER BY lower(gap)
        """.trimIndent(),
    ).bind("contest", contest).bind("generation", generation).bind("head", head)
        .bind("worker", session.workerId).bind("assignment", session.assignment())
        .map { row, _ -> SequenceRange(row.getLong(1), row.getLong(2)) }.list()
    val committed = gaps.firstOrNull()?.let { it.fromSequence - 1 } ?: head
    return WorkerProgress(generation, head, committed, head - committed, gaps)
}

internal class AnalysisStore(private val database: Database, private val contest: String) {
    suspend fun history(generation: Long, worker: String, request: AnalysisHistoryRequest): AnalysisHistory = database.transaction { handle ->
        val session = handle.currentSession(contest, worker, request.sessionId)
        val rule = request.rule
        if (rule !in session.rules) throw WorkerConflict()
        handle.requireTarget(contest, generation)
        val receipts = mutableListOf<ResultRef>()
        val reusable = mutableMapOf<Pair<String, String>, ReusableResult>()
        handle.createQuery(
            """
            SELECT generation_id, outcome FROM analysis_result r
            WHERE contest_id = :contest AND rule_id = :rule AND rule_version = :version AND config_hash = :hash
            AND EXISTS (SELECT 1 FROM generation g WHERE g.contest_id = :contest AND g.id = r.generation_id AND g.state <> 'aborted')
            AND (generation_id = :generation OR outcome->>'inputKey' IS NOT NULL)
            ORDER BY generation_id, sequence, subject
            """.trimIndent(),
        ).bind("contest", contest).bind("generation", generation).bind("rule", rule.ruleId)
            .bind("version", rule.version).bind("hash", rule.configHash)
            .map { row, _ -> row.getLong(1) to Json.decodeFromString<AnalysisOutcome>(row.getString(2)) }
            .forEach { (id, result) ->
                if (id == generation) receipts.add(ResultRef(result.sequence, result.subject))
                result.inputKey?.let { key -> reusable[result.subject to key] = ReusableResult(result.subject, key, result.candidates) }
            }
        AnalysisHistory(receipts, reusable.values.toList())
    }

    suspend fun submit(generation: Long, write: AnalysisWrite): ResultRef = database.transaction { handle ->
        val session = handle.currentSession(contest, write.workerId, write.sessionId)
        val result = write.outcome
        val rule = result.rule
        if (rule !in session.rules) throw WorkerConflict()
        val current = handle.requireTarget(contest, generation)
        if (!result.valid(current.throughSequence)) throw InvalidWorkerRequest()
        val ref = ResultRef(result.sequence, result.subject)
        val previous = handle.createQuery(
            """
            SELECT outcome FROM analysis_result WHERE contest_id = :contest AND generation_id = :generation
            AND rule_id = :rule AND rule_version = :version AND config_hash = :hash AND sequence = :seq AND subject = :subject
            """.trimIndent(),
        ).bind("contest", contest).bind("generation", generation)
            .bind("rule", rule.ruleId).bind("version", rule.version).bind("hash", rule.configHash)
            .bind("seq", result.sequence).bind("subject", result.subject)
            .map { row, _ -> Json.decodeFromString<AnalysisOutcome>(row.getString(1)) }.findOne().orElse(null)
        if (previous != null) {
            if (previous != result) throw AnalysisConflict()
            return@transaction ref
        }

        // Check after idempotency so a lost acknowledgement remains retryable.
        if (result.evaluatedThrough != null && result.evaluatedThrough != current.throughSequence) throw InputAdvanced()

        // Once the worker has declared the exact subject set, no late addition is
        // allowed, even after this rule transfers to a different worker.
        val sealed = handle.createQuery(
            """
            SELECT EXISTS (
                SELECT 1 FROM worker_progress p JOIN worker_session s USING (contest_id, session_id)
                WHERE p.contest_id = :contest AND p.generation_id = :generation AND p.completed @> CAST(:seq AS bigint)
                AND s.registration->'rules' @> CAST(:rules AS jsonb)
            )
            """.trimIndent(),
        ).bind("contest", contest).bind("generation", generation).bind("seq", result.sequence)
            .bind("rules", Json.encodeToString(listOf(rule))).mapTo(Boolean::class.java).one()
        if (sealed) throw AnalysisConflict()
        handle.createUpdate(
            """
            INSERT INTO analysis_result(contest_id, generation_id, sequence, rule_id, rule_version, config_hash, subject, session_id, outcome)
            VALUES (:contest, :generation, :seq, :rule, :version, :hash, :subject, :session, CAST(:outcome AS jsonb))
            """.trimIndent(),
        ).bind("contest", contest).bind("generation", generation).bind("seq", result.sequence)
            .bind("rule", rule.ruleId).bind("version", rule.version).bind("hash", rule.configHash)
            .bind("subject", result.subject).bind("session", session.sessionId).bind("outcome", Json.encodeToString(result)).execute()
        if (current.state == GenerationState.ACTIVE && (result.sequence > current.boundarySequence || result.evaluatedThrough != null)) {
            Reconciliation(handle, contest, current).live(result)
        }
        ref
    }

    suspend fun complete(generation: Long, worker: String, write: CheckpointWrite): WorkerProgress = database.transaction { handle ->
        val session = handle.currentSession(contest, worker, write.sessionId)
        val current = handle.requireTarget(contest, generation)
        val head = current.throughSequence
        val range = write.completed
        if (range.fromSequence !in 1..head || range.throughSequence !in range.fromSequence..head) throw InvalidWorkerRequest()
        val declarations = write.rules.associateBy { it.ruleId }
        if (declarations.size != write.rules.size || declarations.keys != session.rules.map { it.ruleId }.toSet()) throw InvalidWorkerRequest()

        for (rule in session.rules) {
            handle.verifyResults(generation, rule, range, declarations.getValue(rule.ruleId))
        }
        if (session.scoreboard && handle.scoredThrough(contest, generation, session.sessionId) < range.throughSequence) {
            throw IncompleteWork()
        }
        val previous = if (current.state == GenerationState.ACTIVE) handle.progress(contest, generation, head, session) else null
        handle.createUpdate(
            """
            INSERT INTO worker_progress(contest_id, generation_id, worker_id, assignment, session_id, completed)
            VALUES (:contest, :generation, :worker, :assignment, :session, int8multirange(int8range(:start, :end, '[]')))
            ON CONFLICT (contest_id, generation_id, worker_id, assignment) DO UPDATE
            SET completed = worker_progress.completed + excluded.completed, session_id = excluded.session_id
            """.trimIndent(),
        ).bind("contest", contest).bind("generation", generation).bind("worker", worker)
            .bind("assignment", session.assignment()).bind("session", session.sessionId)
            .bind("start", range.fromSequence).bind("end", range.throughSequence).execute()
        val progress = handle.progress(contest, generation, head, session)
        if (previous != null && previous != progress) {
            if (previous.committedThrough < current.boundarySequence && progress.committedThrough >= current.boundarySequence) {
                Reconciliation(handle, contest, current).boundary(session.rules)
            }
            AnalysisJournal(handle, contest).workersChanged()
        }
        progress
    }

    private fun Handle.verifyResults(generation: Long, rule: RuleAssignment, range: SequenceRange, declaration: RuleCompletion) {
        val expected = declaration.results.toSet()
        if (expected.size != declaration.results.size ||
            expected.any { it.sequence !in range.fromSequence..range.throughSequence || !validSubject(it.subject) }
        ) {
            throw InvalidWorkerRequest()
        }
        val stored = createQuery(
            """
            SELECT sequence, subject FROM analysis_result WHERE contest_id = :contest AND generation_id = :generation
            AND rule_id = :rule AND rule_version = :version AND config_hash = :hash AND sequence BETWEEN :start AND :end
            """.trimIndent(),
        ).bind("contest", contest).bind("generation", generation).bind("rule", rule.ruleId)
            .bind("version", rule.version).bind("hash", rule.configHash)
            .bind("start", range.fromSequence).bind("end", range.throughSequence)
            .map { row, _ -> ResultRef(row.getLong(1), row.getString(2)) }.list()
        if (stored.toSet() != expected) throw IncompleteWork()
    }
}

private fun validSubject(subject: String) = subject.isNotBlank() && subject.encodeToByteArray().size <= 1024 && '\u0000' !in subject

internal fun AnalysisOutcome.valid(head: Long) = sequence in 1..head && validSubject(subject) &&
    (evaluatedThrough ?: sequence) >= sequence &&
    (inputKey?.let { evaluatedThrough != null && it.matches(Regex("[0-9a-f]{64}")) } != false) &&
    dependencies.all { it in 1..sequence } && candidates.distinctBy { it.logicalKey }.size == candidates.size &&
    candidates.all { validSubject(it.logicalKey) && it.message.isNotBlank() && '\u0000' !in it.message }
