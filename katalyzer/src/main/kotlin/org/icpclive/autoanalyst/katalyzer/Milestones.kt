package org.icpclive.autoanalyst.katalyzer

import org.icpclive.autoanalyst.adapter.ScoringState
import org.icpclive.autoanalyst.model.v1.AnalysisCandidate
import org.icpclive.autoanalyst.model.v1.CommentaryPriority
import org.icpclive.autoanalyst.model.v1.ContestMetadata
import org.icpclive.autoanalyst.model.v1.Result
import org.icpclive.autoanalyst.model.v1.Run

internal enum class Milestone(val text: String) : Rule {
    PROBLEMS("All problems have now been solved"),
    TEAMS("All teams have solved at least one problem"),
}

// One index per replay, shared by both rules. Rebuild it even through an
// already committed prefix so that later reversals and duplicates are exact.
internal class MilestoneCoverage {
    private val accepted = mutableMapOf<String, Run>()
    private val last = mutableMapOf<Milestone, Evaluation>()
    private val order = compareBy<Run>({ it.testedTimeMs ?: it.contestTimeMs }, { it.contestTimeMs }, { it.id })

    fun update(state: ScoringState, metadataChanged: Boolean): Boolean {
        var changed = metadataChanged
        for (id in state.changedRunIds) {
            val run = checkNotNull(state.submission(id))
            if (!run.isHidden && (run.result as? Result.Icpc)?.verdict?.accepted == true) {
                if (accepted.put(id, run) != run) changed = true
            } else if (accepted.remove(id) != null) {
                changed = true
            }
        }
        return changed
    }

    fun evaluate(rule: Milestone, info: ContestMetadata): Evaluation? {
        val teams = info.teams.filterNot { it.isHidden }.mapTo(mutableSetOf()) { it.id }
        val problems = info.problems.filterNot { it.isHidden }.mapTo(mutableSetOf()) { it.id }
        val required = if (rule == Milestone.TEAMS) teams else problems
        // The last of the first acceptances closes the milestone, regardless
        // of delivery order. A rejudge can change that run or remove it.
        val first = mutableMapOf<String, Run>()
        for (run in accepted.values) {
            if (run.teamId !in teams || run.problemId !in problems) continue
            val id = if (rule == Milestone.TEAMS) run.teamId else run.problemId
            first.merge(id, run) { a, b -> minOf(a, b, order) }
        }
        val closing = if (first.size == required.size) first.values.maxWithOrNull(order) else null
        val candidates = if (closing == null) {
            emptyList()
        } else {
            listOf(
                AnalysisCandidate(
                    "contest",
                    closing.testedTimeMs ?: closing.contestTimeMs,
                    rule.text,
                    listOf(closing.teamId),
                    listOf(closing.problemId),
                    listOf(closing.id),
                    CommentaryPriority.BREAKING,
                ),
            )
        }
        val result = Evaluation("contest", candidates)
        return result.takeUnless { last.put(rule, result) == it }
    }
}
