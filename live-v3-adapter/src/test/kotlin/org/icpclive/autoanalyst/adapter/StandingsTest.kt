package org.icpclive.autoanalyst.adapter

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import org.icpclive.autoanalyst.model.v1.ContestMetadata
import org.icpclive.autoanalyst.model.v1.ContestUpdate
import org.icpclive.autoanalyst.model.v1.Phase
import org.icpclive.autoanalyst.model.v1.Potential
import org.icpclive.autoanalyst.model.v1.ProblemScore
import org.icpclive.autoanalyst.model.v1.Result
import org.icpclive.autoanalyst.model.v1.Run
import org.icpclive.autoanalyst.model.v1.ScoreMerge
import org.icpclive.autoanalyst.model.v1.Scoring
import org.icpclive.autoanalyst.model.v1.Verdict
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.minutes

class StandingsTest {
    private fun fixture(file: String) = Json.decodeFromString<ContestUpdate>(checkNotNull(javaClass.getResource("/$file.v1.json")).readText())
    private val contest = fixture("contest") as ContestMetadata
    private val start = (contest.phase as Phase.Running).startedAt
    private val run = fixture("run") as Run
    private val team = contest.teams.single()
    private val ac = Result.Icpc(Verdict("AC", false, true), false, false)
    private val wa = Result.Icpc(Verdict("WA", true, false), false, false)

    @Test
    fun potentialUsesNativeTieBreakersAndPenaltyOfNextRankedTeam() = runBlocking {
        withContestState { apply ->
            assertEquals(0, apply(contest.copy(teams = listOf(team, team.copy(id = "rival"), team.copy(id = "guest", isOutOfContest = true)))).submissionCount)
            assertEquals(1, apply(run.copy(id = "guest", teamId = "guest", result = ac, contestTimeMs = 60_000)).submissionCount)
            assertEquals(2, apply(run.copy(id = "r-wrong", teamId = "rival", result = wa, contestTimeMs = 120_000)).submissionCount)
            assertEquals(3, apply(run.copy(id = "r-ac", teamId = "rival", result = ac, contestTimeMs = 180_000)).submissionCount)
            val pending = apply(run)
            val rows = pending.snapshot(1, 5, 1, start + 8.minutes).rows
            assertEquals(listOf(0, 1, 2), rows.map { it.rank })
            val cell = rows.last().problems.single() as ProblemScore.Icpc
            assertEquals(1, cell.pendingAttempts)
            assertEquals(Potential(1, 15 * 60_000L), cell.potential)
            val later = pending.snapshot(1, 5, 2, start + 23.minutes).rows
            // Same penalty but a later last acceptance loses the tie break.
            assertEquals(Potential(2, null), (later.last().problems.single() as ProblemScore.Icpc).potential)
        }
    }

    @Test
    fun rejudgingFirstSolveMovesTheFlagAndKeepsOldSnapshotsImmutable() = runBlocking {
        withContestState { apply ->
            assertEquals(0, apply(contest.copy(teams = listOf(team, team.copy(id = "second"), team.copy(id = "hidden", isHidden = true)), freezeTimeMs = 60_000)).submissionCount)
            assertEquals(1, apply(run.copy(id = "hidden", teamId = "hidden", result = ac, contestTimeMs = 5_000)).submissionCount)
            assertEquals(2, apply(run.copy(result = ac)).submissionCount)
            val first = apply(run.copy(id = "other", teamId = "second", result = ac, contestTimeMs = 540_000))
            val changed = apply(run.copy(result = wa))
            val now = start + 10.minutes
            val previous = first.snapshot(1, 4, 1, now).rows
            assertEquals(listOf("007", "second"), previous.map { it.teamId })
            assertTrue((previous.first().problems.single() as ProblemScore.Icpc).firstToSolve)
            assertFalse((previous.last().problems.single() as ProblemScore.Icpc).firstToSolve)
            val next = changed.snapshot(1, 5, 2, now).rows
            assertEquals("second", next.first().teamId)
            assertTrue((next.first().problems.single() as ProblemScore.Icpc).firstToSolve)
            assertEquals(0.0, next.last().score)
            assertEquals(1, (next.last().problems.single() as ProblemScore.Icpc).wrongAttempts)
        }
    }

    @Test
    fun ioiScoresMergePerGroupAndRetainPendingAttempts() = runBlocking {
        withContestState { apply ->
            assertEquals(0, apply(contest.copy(scoring = Scoring.IOI, problems = listOf(contest.problems.single().copy(scoreMerge = ScoreMerge.MAX_PER_GROUP)))).submissionCount)
            fun score(a: Double, b: Double) = Result.Ioi(listOf(a, b), null, 0.0, 0.0, false, false)
            assertEquals(1, apply(run.copy(result = score(12.5, 3.0))).submissionCount)
            assertEquals(2, apply(run.copy(id = "second", contestTimeMs = 500_000, result = score(1.0, 18.0))).submissionCount)
            val state = apply(run.copy(id = "pending", contestTimeMs = 510_000))
            val row = state.snapshot(1, 4, 1, start + 10.minutes).rows.single()
            assertEquals(30.5, row.score)
            assertEquals(ProblemScore.Ioi("bridges", 1, 500_000, 3, 30.5, true), row.problems.single())
        }
    }
}
