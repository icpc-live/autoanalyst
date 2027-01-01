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
import org.icpclive.cds.RunUpdate
import org.icpclive.cds.adapters.addComputedData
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
import org.icpclive.cds.api.toTeamId
import org.icpclive.cds.scoreboard.ContestStateWithScoreboard
import org.icpclive.cds.scoreboard.calculateScoreboard
import org.icpclive.cds.scoreboard.getScoreboardCalculator
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Instant
import org.icpclive.cds.ContestUpdate as LiveUpdate

// Keep one native pipeline per generation. The pinned adapters are sequential:
// when emit returns, all derived events (including corrections to other runs)
// have reached the collector. A duplicate input may produce no event at all.
suspend fun withContestState(block: suspend (apply: suspend (ContestUpdate) -> ScoringState) -> Unit) {
    var latest: ContestStateWithScoreboard? = null
    val changed = mutableSetOf<String>()
    flow<LiveUpdate> {
        block { update ->
            changed.clear()
            emit(
                when (update) {
                    is ContestMetadata -> update.toLive()
                    is Run -> update.toLive()
                },
            )
            ScoringState(checkNotNull(latest) { "Missing contest metadata" }, changed.toSet())
        }
    }.addComputedData {
        // The API already withheld frozen judgements and may now be replaying a thaw.
        submissionResultsAfterFreeze = true
    }.calculateScoreboard(OptimismLevel.NORMAL).collect { event ->
        (event.state.lastEvent as? RunUpdate)?.let { changed.add(it.newInfo.id.value) }
        latest = event
    }
}

// ContestState uses persistent collections. A calculation may retain these values
// while the replay coroutine applies later events.
class ScoringState internal constructor(private val current: ContestStateWithScoreboard, val changedRunIds: Set<String>) {
    private val info = checkNotNull(current.state.infoAfterEvent)
    private val runs = current.state.runsAfterEvent.values
    val submissionCount get() = runs.size

    fun submission(id: String): Run? = current.state.runsAfterEvent[id.toRunId()]?.let { RunUpdate(it).toModel() }

    fun earlierAttempts(run: Run): List<Run> = runs.asSequence()
        .filter { it.teamId.value == run.teamId && !it.isHidden && it.id.value != run.id && it.time.inWholeMilliseconds < run.contestTimeMs }
        .sortedWith(compareBy(RunInfo::time, { it.id.value }))
        .map { RunUpdate(it).toModel() }
        .toList()

    fun standing(run: Run): ProblemStanding? {
        val team = run.teamId.toTeamId()
        val position = current.rankingAfter.order.indexOf(team)
        if (position < 0) return null
        val row = current.scoreboardRowAfter(team)
        val index = info.scoreboardProblems.indexOfFirst { it.id.value == run.problemId }
        val result = row.problemResults.getOrNull(index) as? ICPCProblemResult ?: return null
        return ProblemStanding(current.rankingAfter.ranks[position], row.totalScore, result.isSolved, result.pendingAttempts)
    }

    // As in the original predictor, only this team's pending submissions
    // receive the optimistic treatment. Retain normal rows for its rivals.
    fun optimisticRank(teamId: String): Int {
        val team = teamId.toTeamId()
        val calculator = getScoreboardCalculator(info, OptimismLevel.OPTIMISTIC)
        val attempts = runs.filter { it.teamId == team }.sortedWith(compareBy(RunInfo::time, { it.id.value }))
        val projected = calculator.getScoreboardRow(attempts)
        val rows = current.rankingAfter.order.associateWith { if (it == team) projected else current.scoreboardRowAfter(it) }
        val ranking = calculator.getRanking(rows, current.rankingAfter.order)
        return ranking.ranks[ranking.order.indexOf(team)]
    }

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

data class ProblemStanding(val rank: Int, val score: Double, val solved: Boolean, val pendingAttempts: Int)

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
