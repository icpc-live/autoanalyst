package org.icpclive.autoanalyst.katalyzer

import org.icpclive.autoanalyst.adapter.ScoringState
import org.icpclive.autoanalyst.model.v1.AnalysisCandidate
import org.icpclive.autoanalyst.model.v1.AnalysisOutcome
import org.icpclive.autoanalyst.model.v1.CommentaryPriority
import org.icpclive.autoanalyst.model.v1.ContestMetadata
import org.icpclive.autoanalyst.model.v1.Result
import org.icpclive.autoanalyst.model.v1.RuleAssignment
import org.icpclive.autoanalyst.model.v1.Run
import org.icpclive.autoanalyst.model.v1.Scoring
import org.icpclive.autoanalyst.model.v1.WorkerFrame

internal sealed interface Rule

internal interface MetadataRule : Rule {
    fun evaluate(previous: ContestMetadata?, current: ContestMetadata): List<Evaluation>
}

// Null means the input has no applicable subject. An evaluation with no
// candidates is a positive declaration that the subject produced nothing.
internal interface RunRule : Rule {
    fun evaluate(change: RunChange): Evaluation?
}

internal data class Evaluation(val subject: String, val candidates: List<AnalysisCandidate>)

internal class RunChange(
    val before: ScoringState?,
    val after: ScoringState,
    val run: Run,
    val trigger: Boolean,
    val freezeTimeMs: Long?,
) {
    val previous = before?.submission(run.id)
    val key = "submission:${run.id}"
    val team = "{team:${run.teamId}}"
    val problem = "{problem:${run.problemId}}"
    val standing by lazy { after.standing(run) }

    fun empty() = Evaluation(key, emptyList())

    fun message(
        text: String,
        priority: CommentaryPriority,
        tags: List<String> = emptyList(),
        identity: String = key,
    ) = Evaluation(
        identity,
        listOf(
            AnalysisCandidate(
                identity,
                run.testedTimeMs ?: run.contestTimeMs,
                text,
                listOf(run.teamId),
                listOf(run.problemId),
                listOf(run.id),
                priority,
                tags,
            ),
        ),
    )
}

private inline fun <reified T : Rule> List<ConfiguredRule>.ofType() = mapNotNull { (assignment, rule) ->
    if (rule is T) assignment to rule else null
}

private inline fun <T> RuleAssignment.evaluateAt(sequence: Long, subject: String, action: () -> T): T = try {
    action()
} catch (e: Exception) {
    log.atError().addKeyValue("ruleId", ruleId).addKeyValue("version", version)
        .addKeyValue("sequence", sequence).addKeyValue("subject", subject)
        .addKeyValue("cause", e.javaClass.simpleName).log("rule_failed")
    throw e
}

// One upstream update can cause live-v3 to correct several computed runs.
// Evaluate the net change per run after all derived updates have settled.
internal class RuleEngine(rules: List<ConfiguredRule>, private val committedThrough: Long = 0) {
    private val contestRules = rules.ofType<MetadataRule>()
    private val runRules = rules.ofType<RunRule>()
    private val milestones = rules.ofType<Milestone>()
    private val coverage = MilestoneCoverage()
    private var metadata: ContestMetadata? = null
    private var metadataAt = 0L
    private var last: ScoringState? = null
    private val revisions = mutableMapOf<String, Long>()

    fun apply(frame: WorkerFrame.Update, state: ScoringState): List<AnalysisOutcome> {
        val input = frame.data
        val results = mutableListOf<AnalysisOutcome>()
        if (input is ContestMetadata) {
            if (frame.sequence > committedThrough) {
                val dependencies = listOf(metadataAt, frame.sequence).filter { it > 0 }
                for ((assignment, rule) in contestRules) {
                    for (evaluation in assignment.evaluateAt(frame.sequence, "contest") { rule.evaluate(metadata, input) }) {
                        results.add(AnalysisOutcome(frame.sequence, assignment, evaluation.subject, dependencies, evaluation.candidates))
                    }
                }
            }
            metadata = input
            metadataAt = frame.sequence
        }
        val info = checkNotNull(metadata)
        val before = last
        last = state
        // Rebuild state and input provenance from zero even when a compatible
        // checkpoint already covers the rules for the beginning of this replay.
        if (frame.sequence > committedThrough && info.scoring == Scoring.ICPC) {
            for (id in state.changedRunIds.sorted()) {
                val run = checkNotNull(state.submission(id))
                val change = RunChange(before, state, run, id == (input as? Run)?.id, info.freezeTimeMs)
                for ((assignment, rule) in runRules) {
                    val evaluation = assignment.evaluateAt(frame.sequence, "submission:$id") { rule.evaluate(change) } ?: continue
                    // The previous head identifies the complete standings input.
                    // Retain direct metadata and submission references as well.
                    val dependencies = listOfNotNull(metadataAt, revisions[id], frame.sequence - 1, frame.sequence)
                        .filter { it > 0 }.distinct().sorted()
                    results.add(AnalysisOutcome(frame.sequence, assignment, evaluation.subject, dependencies, evaluation.candidates))
                }
            }
        }
        if (input is Run) revisions[input.id] = frame.sequence
        if (milestones.isNotEmpty() && info.scoring == Scoring.ICPC && coverage.update(state, input is ContestMetadata)) {
            for ((assignment, rule) in milestones) {
                val evaluation = assignment.evaluateAt(frame.sequence, "contest") { coverage.evaluate(rule, info) } ?: continue
                if (frame.sequence <= committedThrough) continue
                val closing = evaluation.candidates.singleOrNull()?.submissionIds?.single()
                val dependencies = listOfNotNull(metadataAt, revisions[closing], frame.sequence - 1, frame.sequence)
                    .filter { it > 0 }.distinct().sorted()
                results.add(AnalysisOutcome(frame.sequence, assignment, evaluation.subject, dependencies, evaluation.candidates))
            }
        }
        return results
    }
}

private fun Run.firstSolve(): Boolean {
    val verdict = result as? Result.Icpc ?: return false
    return !isHidden && verdict.verdict.accepted && verdict.isFirstToSolveRun
}

internal object ProblemFirstSolved : RunRule {
    override fun evaluate(change: RunChange): Evaluation? = with(change) {
        val wasFirst = previous?.firstSolve() == true
        if (!run.firstSolve()) {
            // A fresh replay may start directly at a corrected verdict. Even
            // without a prior AC in this generation it covers this subject.
            val judged = trigger && !run.isHidden && run.result is Result.Icpc
            return if (wasFirst || judged) empty() else null
        }
        if (wasFirst && previous.teamId == run.teamId && previous.problemId == run.problemId &&
            previous.contestTimeMs == run.contestTimeMs && previous.testedTimeMs == run.testedTimeMs
        ) {
            return null
        }
        message("$team is the first team to solve problem $problem", CommentaryPriority.BREAKING)
    }
}

internal class RankingChange(val breaking: Int, val normal: Int) : RunRule {
    override fun evaluate(change: RunChange): Evaluation? = with(change) {
        val result = run.result as? Result.Icpc ?: return null
        if (!trigger || run.isHidden || result.verdict == (previous?.result as? Result.Icpc)?.verdict) return null
        val row = standing ?: return null
        val old = before?.standing(run)
        if (row.rank <= 0 || (old?.solved == true) == row.solved) return empty()
        val rank = when (row.rank) {
            1 -> "leading the competition"
            2 -> "the runner-up"
            else -> "at rank ${row.rank}"
        }
        if (!row.solved) {
            return message("$team is now $rank after $problem was rejudged", CommentaryPriority.BREAKING, identity = "$key:lost")
        }
        val priority = when {
            row.rank <= breaking -> CommentaryPriority.BREAKING
            row.rank <= normal -> CommentaryPriority.NORMAL
            else -> CommentaryPriority.LOW
        }
        val solved = row.score.toInt()
        val text = when {
            old == null || old.score == 0.0 -> "$team solves its first problem, $problem, and is now $rank"
            row.rank == 1 && old.rank == 1 -> "$team extends its lead by solving $problem. It has now solved $solved problems"
            else -> "$team solves $problem and is now $rank with $solved problems solved"
        }
        message(text, priority, listOf("accepted"), "$key:solved")
    }
}

internal class RankPredictor(private val threshold: Int, private val frozenThreshold: Int) : RunRule {
    override fun evaluate(change: RunChange): Evaluation? = with(change) {
        // A judgement is not a new evaluation of the historical prediction.
        if (!trigger || previous != null || run.isHidden || run.result !is Result.Pending) return null
        val row = standing ?: return null
        if (row.rank <= 0) return empty()
        val tags = listOf("submission")
        val submitted = "$team submitted a solution for $problem"
        if (row.solved) return message("Despite already having solved it, $submitted", CommentaryPriority.LOW, tags)
        if (freezeTimeMs != null && run.contestTimeMs >= freezeTimeMs) {
            return if (row.rank <= frozenThreshold) message(submitted, CommentaryPriority.LOW, tags) else empty()
        }
        if (row.pendingAttempts > 1) return empty()
        val projected = after.optimisticRank(run.teamId)
        if (projected !in 1..threshold) return empty()
        val prediction = when {
            projected == 1 && row.rank == 1 && row.score > 0 -> "extend their lead"
            projected == 1 -> "lead the competition"
            projected == 2 -> "become the runner-up"
            else -> "reach rank $projected"
        }
        message("$submitted. If correct, they might $prediction", CommentaryPriority.NORMAL, tags)
    }
}

internal class RejectedSubmissions(private val normalRankThreshold: Int) : RunRule {
    override fun evaluate(change: RunChange): Evaluation? = with(change) {
        val result = run.result as? Result.Icpc ?: return null
        if (!trigger || run.isHidden || result.verdict == (previous?.result as? Result.Icpc)?.verdict) return null
        // An AC explicitly supersedes a previous rejection, even when replay
        // starts with the corrected verdict.
        if (result.verdict.accepted) return empty()
        val rank = standing?.rank ?: return null
        if (rank <= 0) return empty()
        // Legacy commentary follows the team's attempts across all problems
        // until its first solve. Pending attempts describe what was known then.
        val attempts = before?.earlierAttempts(run).orEmpty()
        if (attempts.any { (it.result as? Result.Icpc)?.verdict?.accepted == true }) return empty()
        val priority = if (rank <= normalRankThreshold) CommentaryPriority.NORMAL else CommentaryPriority.LOW
        val text = buildString {
            append("$team fails ")
            append(if (attempts.isEmpty()) "its first attempt" else "again")
            append(" on $problem due to ${result.shortOutcome()}")
            if (attempts.isNotEmpty()) {
                append(". Previous attempts:")
                for (attempt in attempts) append(" ${attempt.result.shortOutcome()}")
            }
        }
        message(text, priority, listOf("rejected"))
    }

    private fun Result.shortOutcome(): String = when (this) {
        is Result.Pending -> "(pending)"
        is Result.Icpc -> if (verdict.addsPenalty) verdict.shortName else "(${verdict.shortName})"
        is Result.Ioi -> error("Expected an ICPC verdict")
    }
}
