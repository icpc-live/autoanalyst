package org.icpclive.autoanalyst.model.v1

import kotlinx.serialization.Serializable

@Serializable
enum class CommentaryPriority { LOW, NORMAL, BREAKING }

@Serializable
data class AnalysisCandidate(
    val logicalKey: String,
    val contestTimeMs: Long,
    val message: String,
    val teamIds: List<String> = emptyList(),
    val problemIds: List<String> = emptyList(),
    val submissionIds: List<String> = emptyList(),
    val priority: CommentaryPriority = CommentaryPriority.NORMAL,
    val tags: List<String> = emptyList(),
)

// A successful evaluation can yield zero candidates. Missing or failed work has no outcome.
@Serializable
data class AnalysisOutcome(
    val sequence: Long,
    val rule: RuleAssignment,
    val subject: String,
    val dependencies: List<Long>,
    val candidates: List<AnalysisCandidate>,
)

@Serializable
data class AnalysisWrite(val workerId: String, val sessionId: String, val outcome: AnalysisOutcome)

@Serializable
data class ResultRef(val sequence: Long, val subject: String)

@Serializable
data class RuleCompletion(val ruleId: String, val results: List<ResultRef>)

@Serializable
data class SequenceRange(val fromSequence: Long, val throughSequence: Long)

@Serializable
data class CheckpointWrite(val sessionId: String, val completed: SequenceRange, val rules: List<RuleCompletion>)

@Serializable
data class WorkerProgress(
    val generationId: Long,
    val headSequence: Long,
    val committedThrough: Long,
    val lag: Long,
    val incomplete: List<SequenceRange>,
)
