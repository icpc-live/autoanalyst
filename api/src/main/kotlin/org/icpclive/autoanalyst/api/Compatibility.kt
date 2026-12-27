package org.icpclive.autoanalyst.api

import org.icpclive.autoanalyst.model.v1.ContestMetadata
import org.icpclive.autoanalyst.model.v1.Phase
import org.icpclive.autoanalyst.model.v1.Result
import org.icpclive.autoanalyst.model.v1.Run

// A target is immutable. Re-evaluate every dependent comparison on a metadata
// change, and only the affected submission on each run replacement.
internal class Compatibility(private val target: RestTarget, private val live: Boolean = false) {
    private val differences = linkedSetOf<String>()
    val issues: Set<String> get() = differences
    private var teams = emptySet<String>()
    private var problems = emptySet<String>()

    fun compare(input: LiveInput) {
        differences.clear()
        val info = input.original
        if (info == null) {
            differences.add("contest")
            return
        }
        compareMetadata(info)
        for (id in target.runs.keys) compareRun(id, input.runs[id])
        for ((id, run) in input.runs) if (id !in target.runs) compareRun(id, run)
    }

    private fun compareMetadata(info: ContestMetadata) {
        if (info.name != target.name || info.durationMs != target.durationMs || info.freezeTimeMs != target.freezeTimeMs ||
            info.penaltyPerWrongAttemptMs != target.penaltyMs
        ) {
            differences.add("contest")
        }
        if (!target.phase.compatible(info.phase, live)) differences.add("state")
        val actualTeams = info.teams.associateBy { it.id }
        val countries = info.organizations.associate { it.id to it.country }
        val actualProblems = info.problems.associateBy { it.id }
        teams = actualTeams.keys
        problems = actualProblems.keys
        for ((id, expected) in target.teams) {
            val team = actualTeams[id]
            // The native CLICS adapter also uses the organization's country as a group.
            val country = countries[expected.organization]?.takeIf { it.isNotEmpty() }
            val groups = if (country == null) expected.groups else expected.groups + country
            if (team == null || team.name != expected.name || team.displayName != expected.display ||
                team.organizationId != expected.organization || team.isHidden != expected.hidden ||
                team.groupIds.toSet() != groups
            ) {
                differences.add("team/$id")
            }
        }
        for ((id, expected) in target.problems) {
            val problem = actualProblems[id]
            if (problem == null || TargetProblem(problem.name, problem.label, problem.ordinal, problem.color) != expected) {
                differences.add("problem/$id")
            }
        }
        if (live) {
            for (id in teams - target.teams.keys) differences.add("team/$id")
            for (id in problems - target.problems.keys) differences.add("problem/$id")
        }
    }

    fun compareRun(id: String, actual: Run?) {
        val expected = target.runs[id]
        val mismatch = when {
            actual == null || actual.isHidden -> expected != null
            actual.teamId !in teams || actual.problemId !in problems -> true
            expected == null -> live
            !actual.sameSubmission(expected) -> true
            expected.result is Result.Pending -> live && actual.result !is Result.Pending
            else -> actual.result != expected.result || actual.testedTimeMs != expected.testedTimeMs
        }
        if (mismatch) differences.add("submission/$id") else differences.remove("submission/$id")
    }
}

private fun Phase.compatible(actual: Phase, live: Boolean): Boolean {
    if (this == actual) return true
    if (live) return false
    return when (this) {
        is Phase.Before -> actual !is Phase.Before

        is Phase.Running -> when (actual) {
            is Phase.Running -> startedAt == actual.startedAt && frozenAt == null && actual.frozenAt != null
            is Phase.Over -> startedAt == actual.startedAt
            is Phase.Finalized -> startedAt == actual.startedAt
            else -> false
        }

        is Phase.Over -> actual is Phase.Finalized && startedAt == actual.startedAt && finishedAt == actual.finishedAt

        is Phase.Finalized -> false
    }
}
