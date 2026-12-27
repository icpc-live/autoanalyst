package org.icpclive.autoanalyst.adapter

import kotlinx.coroutines.flow.flow
import org.icpclive.autoanalyst.model.v1.ContestMetadata
import org.icpclive.autoanalyst.model.v1.ContestUpdate
import org.icpclive.autoanalyst.model.v1.Potential
import org.icpclive.autoanalyst.model.v1.ProblemScore
import org.icpclive.autoanalyst.model.v1.Run
import org.icpclive.autoanalyst.model.v1.Scoreboard
import org.icpclive.autoanalyst.model.v1.Scoring
import org.icpclive.autoanalyst.model.v1.Standing
import org.icpclive.cds.adapters.addComputedData
import org.icpclive.cds.adapters.contestState
import org.icpclive.cds.api.ContestInfo
import org.icpclive.cds.api.ContestStatus
import org.icpclive.cds.api.ICPCProblemResult
import org.icpclive.cds.api.IOIProblemResult
import org.icpclive.cds.api.OptimismLevel
import org.icpclive.cds.api.ProblemId
import org.icpclive.cds.api.RunInfo
import org.icpclive.cds.api.TeamId
import org.icpclive.cds.api.Verdict
import org.icpclive.cds.api.toRunId
import org.icpclive.cds.scoreboard.getScoreboardCalculator
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Instant
import org.icpclive.cds.ContestUpdate as LiveUpdate

// Keep one native pipeline per generation. The pinned adapters are sequential:
// when emit returns, all derived events (including corrections to other runs)
// have reached the collector. A duplicate input may produce no event at all.
suspend fun withContestState(block: suspend (apply: suspend (ContestUpdate) -> ScoringState) -> Unit) {
    var latest: ScoringState? = null
    flow<LiveUpdate> {
        block { update ->
            emit(
                when (update) {
                    is ContestMetadata -> update.toLive()
                    is Run -> update.toLive()
                },
            )
            checkNotNull(latest) { "Missing contest metadata" }
        }
    }.addComputedData {
        // The API already withheld frozen judgements and may now be replaying a thaw.
        submissionResultsAfterFreeze = true
    }.contestState().collect { event ->
        event.infoAfterEvent?.let { latest = ScoringState(it, event.runsAfterEvent.values) }
    }
}

// ContestState uses persistent collections. A calculation may retain these values
// while the replay coroutine applies later events.
class ScoringState internal constructor(private val info: ContestInfo, private val runs: Collection<RunInfo>) {
    val submissionCount get() = runs.size

    fun contestTimeMs(now: Instant): Long = when (val phase = info.status) {
        is ContestStatus.BEFORE -> 0L
        is ContestStatus.RUNNING -> ((now - phase.startedAt) * info.emulationSpeed).inWholeMilliseconds.coerceIn(0, info.contestLength.inWholeMilliseconds)
        is ContestStatus.OVER, is ContestStatus.FINALIZED -> info.contestLength.inWholeMilliseconds
    }

    fun snapshot(generationId: Long, throughSequence: Long, revision: Long, now: Instant): Scoreboard {
        val time = contestTimeMs(now)
        val rows = RankingCalculation(info, runs, time).standings()
        return Scoreboard(generationId, throughSequence, revision, now, time, Scoring.valueOf(info.resultType.name), rows)
    }
}

private class RankingCalculation(private val info: ContestInfo, runs: Collection<RunInfo>, private val time: Long) {
    private val calculator = getScoreboardCalculator(info, OptimismLevel.NORMAL)
    private val byTeam = runs.sortedWith(compareBy(RunInfo::time, { it.id.value })).groupBy { it.teamId }
    private val rows = info.teams.keys.associateWith { calculator.getScoreboardRow(byTeam[it].orEmpty()) }
    private val ranking = calculator.getRanking(rows)

    fun standings() = ranking.order.mapIndexed { index, team ->
        val row = rows.getValue(team)
        val rank = ranking.ranks[index]
        val problems = row.problemResults.zip(info.scoreboardProblems) { result, problem ->
            val last = result.lastSubmitTime?.inWholeMilliseconds
            when (result) {
                is ICPCProblemResult -> ProblemScore.Icpc(
                    problem.id.value,
                    result.pendingAttempts,
                    last,
                    result.wrongAttempts,
                    result.isSolved,
                    result.isFirstToSolve,
                    if (rank > 0 && !result.isSolved) potential(team, problem.id) else null,
                )

                is IOIProblemResult -> ProblemScore.Ioi(
                    problem.id.value,
                    result.pendingAttempts,
                    last,
                    result.totalAttempts,
                    result.score,
                    result.isFirstBest,
                )
            }
        }
        Standing(team.value, rank, row.totalScore, row.penalty.inWholeMilliseconds, problems)
    }

    private fun potential(team: TeamId, problem: ProblemId): Potential {
        val solve = RunInfo(
            id = "hypothetical".toRunId(),
            result = Verdict.Accepted.toICPCRunResult(),
            problemId = problem,
            teamId = team,
            time = time.milliseconds,
            languageId = null,
        )
        val attempts = byTeam[team].orEmpty() + solve
        val candidate = calculator.getScoreboardRow(attempts.sortedBy { it.time })
        // Ask the native calculator to handle ties, unranked teams and penalty modes.
        val projected = calculator.getRanking(rows + (team to candidate), ranking.order)
        val position = projected.order.indexOf(team)
        val rank = projected.ranks[position]
        val next = projected.order.indices.firstOrNull { i ->
            projected.order[i] != team && projected.ranks[i] >= rank
        }?.let { rows.getValue(projected.order[it]) }
        val margin = next?.takeIf { it.totalScore == candidate.totalScore }?.let { (it.penalty - candidate.penalty).inWholeMilliseconds }
        return Potential(rank, margin)
    }
}
