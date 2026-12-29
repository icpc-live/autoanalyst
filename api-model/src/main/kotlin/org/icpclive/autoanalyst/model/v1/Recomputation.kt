package org.icpclive.autoanalyst.model.v1

import kotlinx.serialization.Serializable

@Serializable
data class RecomputeScope(
    val fromMs: Long = 0,
    val toMs: Long? = null,
    val teams: List<String> = emptyList(),
    val problems: List<String> = emptyList(),
) {
    fun includes(run: Run) = !run.isHidden && run.contestTimeMs >= fromMs && (toMs == null || run.contestTimeMs < toMs) &&
        (teams.isEmpty() || run.teamId in teams) && (problems.isEmpty() || run.problemId in problems)
}

@Serializable
data class RecomputeRequest(val jobId: String, val rules: List<RuleAssignment>, val scope: RecomputeScope = RecomputeScope(), val dryRun: Boolean = true) {
    fun valid(): Boolean {
        val contestRules = setOf("AllProblemsSolved", "AllTeamsSolvedOneProblem", "ContestStatusTransitions")
        val submissionRules = setOf("ProblemFirstSolved", "RankingChange", "RankPredictor", "RejectedSubmissions", "SmallFixAfterAccepted")
        return rules.isNotEmpty() && WorkerRegistration(jobId, jobId, false, rules).valid() &&
            rules.all { it.ruleId in submissionRules || (it.ruleId in contestRules && scope == RecomputeScope()) } &&
            scope.fromMs >= 0 && (scope.toMs == null || scope.toMs > scope.fromMs) &&
            (scope.teams + scope.problems).none { it.isBlank() || '\u0000' in it }
    }
}

@Serializable
data class RecomputeSubject(val ruleId: String, val subject: String) {
    // Ranking transitions distinguish gaining and losing a solve. They
    // share the submission's scope while retaining separate logical keys.
    fun submissionId(): String? {
        if (!subject.startsWith("submission:")) return null
        val id = subject.removePrefix("submission:")
        return if (ruleId == "RankingChange" && (id.endsWith(":solved") || id.endsWith(":lost"))) id.substringBeforeLast(':') else id
    }
}

fun AnalysisOutcome.target() = RecomputeSubject(rule.ruleId, subject)

@Serializable
data class RecomputeJob(
    val generationId: Long,
    val throughSequence: Long,
    val staged: List<RecomputeSubject>,
    val report: RecomputeReport? = null,
)

@Serializable
data class RecomputeBatch(val outcomes: List<AnalysisOutcome>)

@Serializable
data class RecomputeReceipt(val count: Int)

@Serializable
data class RecomputeFinish(val throughSequence: Long, val subjects: List<RecomputeSubject>, val deferred: List<RecomputeSubject> = emptyList())

@Serializable
enum class RecomputeAction { CREATE, UPDATE, RETRACT, RESTORE, CONFIRM }

@Serializable
data class RecomputeChange(
    val ruleId: String,
    val logicalKey: String,
    val action: RecomputeAction,
    val proposed: CommentaryContent,
    val previous: CommentaryContent? = null,
)

@Serializable
data class RecomputeReport(
    val jobId: String,
    val generationId: Long,
    val throughSequence: Long,
    val dryRun: Boolean,
    val evaluated: Int,
    val changes: List<RecomputeChange>,
    val conflicts: List<RecomputeSubject>,
    val deferred: List<RecomputeSubject>,
)
