package org.icpclive.autoanalyst.api

import kotlinx.serialization.json.Json
import org.icpclive.autoanalyst.model.v1.AnalysisOutcome
import org.icpclive.autoanalyst.model.v1.ContestUpdate
import org.icpclive.autoanalyst.model.v1.Generation
import org.icpclive.autoanalyst.model.v1.GenerationState
import org.icpclive.autoanalyst.model.v1.RecomputeBatch
import org.icpclive.autoanalyst.model.v1.RecomputeFinish
import org.icpclive.autoanalyst.model.v1.RecomputeJob
import org.icpclive.autoanalyst.model.v1.RecomputeReceipt
import org.icpclive.autoanalyst.model.v1.RecomputeReport
import org.icpclive.autoanalyst.model.v1.RecomputeRequest
import org.icpclive.autoanalyst.model.v1.RecomputeSubject
import org.icpclive.autoanalyst.model.v1.Run
import org.icpclive.autoanalyst.model.v1.target
import org.jdbi.v3.core.Handle

internal class UnknownJob : RuntimeException()

internal class RecomputationStore(private val database: Database, private val contest: String) {
    private data class Job(
        val request: RecomputeRequest,
        val generation: Long,
        val head: Long,
        val order: Long,
        val owners: Map<String, String>,
        val finish: RecomputeFinish?,
        val report: RecomputeReport?,
    )

    private fun Handle.job(id: String): Job? = createQuery(
        "SELECT * FROM recomputation_job WHERE contest_id = :contest AND job_id = :job FOR UPDATE",
    ).bind("contest", contest).bind("job", id).map { row, _ ->
        Job(
            Json.decodeFromString(row.getString("request")),
            row.getLong("generation_id"),
            row.getLong("through_sequence"),
            row.getLong("started_order"),
            Json.decodeFromString(row.getString("owners")),
            row.getString("finish")?.let { Json.decodeFromString(it) },
            row.getString("report")?.let { Json.decodeFromString(it) },
        )
    }.findOne().orElse(null)

    // Registration and finish serialize with assignment changes, cutover,
    // appends and result writes. No lock survives an HTTP request.
    private fun Handle.lockContest() {
        createQuery("SELECT id FROM contest WHERE id = :contest FOR UPDATE").bind("contest", contest)
            .mapTo(String::class.java).findOne().orElseThrow { ObsoleteGeneration() }
    }

    private fun Handle.active(): Generation = workerTarget(contest, exclusive = true)?.takeIf { it.state == GenerationState.ACTIVE }
        ?: throw ObsoleteGeneration()

    private fun Handle.owners(request: RecomputeRequest): Map<String, String> {
        val selected = request.rules.map { it.ruleId }.toSet()
        return createQuery("SELECT * FROM worker_session WHERE contest_id = :contest AND closed_at IS NULL")
            .bind("contest", contest).map { row, _ -> row.session() }.list()
            .flatMap { owner -> owner.rules.filter { it.ruleId in selected }.map { it.ruleId to owner.sessionId } }.toMap()
    }

    suspend fun register(request: RecomputeRequest): RecomputeJob = database.transaction { h ->
        if (!request.valid()) throw InvalidWorkerRequest()
        h.lockContest()
        val prior = h.job(request.jobId)
        if (prior != null && prior.request != request) throw AnalysisConflict()
        if (prior?.report != null) return@transaction RecomputeJob(prior.generation, prior.head, emptyList(), prior.report)
        val active = h.active()
        if (prior == null) {
            val info = ActiveContest.View(h, contest, active).state().contest
            if (!info.teams.map { it.id }.containsAll(request.scope.teams) ||
                !info.problems.map { it.id }.containsAll(request.scope.problems)
            ) {
                throw InvalidWorkerRequest()
            }
            h.execute(
                "INSERT INTO recomputation_job(contest_id,job_id,generation_id,through_sequence,request,owners) VALUES (?,?,?,?,CAST(? AS jsonb),CAST(? AS jsonb))",
                contest,
                request.jobId,
                active.id,
                active.throughSequence,
                Json.encodeToString(request),
                Json.encodeToString(h.owners(request)),
            )
        } else if (prior.generation != active.id) {
            throw ObsoleteGeneration()
        }
        val staged = h.createQuery(
            "SELECT rule_id, subject FROM recomputation_result WHERE contest_id = :contest AND job_id = :job ORDER BY rule_id,subject",
        ).bind("contest", contest).bind("job", request.jobId).map { row, _ -> RecomputeSubject(row.getString(1), row.getString(2)) }.list()
        RecomputeJob(active.id, prior?.head ?: active.throughSequence, staged)
    }

    private fun Handle.runs(job: Job, ids: Set<String>): Map<String, Run> {
        if (ids.isEmpty()) return emptyMap()
        return createQuery(
            """
            SELECT DISTINCT ON (submission_id) payload FROM generation_event
            WHERE contest_id = :contest AND generation_id = :id AND sequence <= :head AND submission_id IN (<ids>)
            ORDER BY submission_id, sequence DESC
            """.trimIndent(),
        ).bind("contest", contest).bind("id", job.generation).bind("head", job.head).bindList("ids", ids)
            .map { row, _ -> Json.decodeFromString<ContestUpdate>(row.getString(1)) as Run }.list().associateBy { it.id }
    }

    private fun AnalysisOutcome.inScope(job: Job, runs: Map<String, Run>): Boolean {
        if (rule !in job.request.rules || !valid(job.head) || evaluatedThrough != job.head) return false
        when (rule.ruleId) {
            "ContestStatusTransitions" -> if (subject !in setOf("contest:start", "contest:freeze", "contest:finish")) return false

            "AllProblemsSolved", "AllTeamsSolvedOneProblem" -> if (subject != "contest") return false

            else -> {
                val run = runs[target().submissionId()] ?: return false
                if (!job.request.scope.includes(run)) return false
                if (candidates.any { it.submissionIds != listOf(run.id) || it.teamIds != listOf(run.teamId) || it.problemIds != listOf(run.problemId) }) return false
            }
        }
        return candidates.all { it.logicalKey == subject }
    }

    suspend fun stage(id: String, batch: RecomputeBatch): RecomputeReceipt = database.transaction { h ->
        val job = h.job(id) ?: throw UnknownJob()
        if (job.report != null) throw AnalysisConflict()
        h.requireTarget(contest, job.generation)
        if (batch.outcomes.size !in 1..100) throw InvalidWorkerRequest()
        val runs = h.runs(job, batch.outcomes.mapNotNull { it.target().submissionId() }.toSet())
        for (result in batch.outcomes) {
            if (!result.inScope(job, runs)) throw InvalidWorkerRequest()
            val changed = h.execute(
                """
                INSERT INTO recomputation_result(contest_id,job_id,rule_id,subject,outcome)
                VALUES (?,?,?,?,CAST(? AS jsonb))
                ON CONFLICT (contest_id,job_id,rule_id,subject) DO UPDATE SET outcome = excluded.outcome
                WHERE recomputation_result.outcome = excluded.outcome
                """.trimIndent(),
                contest,
                id,
                result.rule.ruleId,
                result.subject,
                Json.encodeToString(result),
            )
            if (changed != 1) throw AnalysisConflict()
        }
        RecomputeReceipt(batch.outcomes.size)
    }

    suspend fun finish(id: String, request: RecomputeFinish): RecomputeReport = database.transaction { h ->
        h.lockContest()
        val job = h.job(id) ?: throw UnknownJob()
        if (job.report != null) {
            if (request != job.finish) throw AnalysisConflict()
            return@transaction job.report
        }
        val generation = h.active()
        if (generation.id != job.generation) throw ObsoleteGeneration()
        val results = h.createQuery(
            "SELECT outcome FROM recomputation_result WHERE contest_id = :contest AND job_id = :job ORDER BY rule_id,subject",
        ).bind("contest", contest).bind("job", id).map { row, _ -> Json.decodeFromString<AnalysisOutcome>(row.getString(1)) }.list()
        val expected = results.mapTo(hashSetOf()) { it.target() }
        if (request.throughSequence != job.head || request.subjects.size != expected.size || request.subjects.toSet() != expected ||
            request.deferred.any { it in expected || it.ruleId !in job.request.rules.map { r -> r.ruleId } }
        ) {
            throw IncompleteWork()
        }
        val conflicts = h.conflicts(job, results)
        val reconciliation = Reconciliation(h, contest, generation)
        ActiveContest.View(h, contest, generation).commentary().lock()
        if (!job.request.dryRun) {
            h.execute("UPDATE recomputation_result SET applied=true WHERE contest_id=? AND job_id=?", contest, id)
            for (key in conflicts) {
                h.execute("UPDATE recomputation_result SET applied=false WHERE contest_id=? AND job_id=? AND rule_id=? AND subject=?", contest, id, key.ruleId, key.subject)
            }
        }
        val changes = results.filterNot { it.target() in conflicts }.flatMap { result ->
            reconciliation.reconcile(result, job.request.dryRun)
        }
        val report = RecomputeReport(id, generation.id, job.head, job.request.dryRun, results.size, changes, conflicts.toList(), request.deferred)
        h.execute(
            "UPDATE recomputation_job SET finish=CAST(? AS jsonb), report=CAST(? AS jsonb), finished_order=nextval('public.analysis_order') WHERE contest_id=? AND job_id=?",
            Json.encodeToString(request),
            Json.encodeToString(report),
            contest,
            id,
        )
        report
    }

    private fun Handle.conflicts(job: Job, results: List<AnalysisOutcome>): Set<RecomputeSubject> {
        val owners = owners(job.request)
        val written = createQuery(
            """
            SELECT rule_id, subject FROM analysis_result
            WHERE contest_id = :contest AND generation_id = :id AND written_order > :start
            UNION
            SELECT rule_id, subject FROM recomputation_result JOIN recomputation_job USING (contest_id,job_id)
            WHERE contest_id = :contest AND generation_id = :id AND applied AND finished_order > :start
            """.trimIndent(),
        ).bind("contest", contest).bind("id", job.generation).bind("start", job.order)
            .map { row, _ -> RecomputeSubject(row.getString(1), row.getString(2)) }.list().toSet()
        val updates = createQuery(
            "SELECT payload FROM generation_event WHERE contest_id = :contest AND generation_id = :id AND sequence > :head",
        ).bind("contest", contest).bind("id", job.generation).bind("head", job.head)
            .map { row, _ -> Json.decodeFromString<ContestUpdate>(row.getString(1)) }.list()
        val changed = updates.filterIsInstance<Run>()
        val metadataChanged = changed.size != updates.size
        val affected = runs(job, changed.map { it.id }.toSet()).values + changed
        val inputs = if (affected.isEmpty()) emptyMap() else runs(job, results.mapNotNull { it.target().submissionId() }.toSet())
        fun changedInput(key: RecomputeSubject): Boolean {
            if (metadataChanged) return true
            if (affected.isEmpty()) return false
            val run = inputs[key.submissionId()] ?: return true
            return affected.any {
                it.id == run.id || when (key.ruleId) {
                    "SmallFixAfterAccepted" -> it.teamId == run.teamId && it.problemId == run.problemId && it.contestTimeMs < run.contestTimeMs
                    "ProblemFirstSolved" -> it.problemId == run.problemId
                    else -> false
                }
            }
        }
        return results.map { it.target() }.filterTo(linkedSetOf()) { key ->
            owners[key.ruleId] != job.owners[key.ruleId] || key in written || changedInput(key)
        }
    }
}
