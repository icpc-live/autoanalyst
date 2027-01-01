package org.icpclive.autoanalyst.katalyzer

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import org.icpclive.autoanalyst.adapter.withContestState
import org.icpclive.autoanalyst.model.v1.AnalysisOutcome
import org.icpclive.autoanalyst.model.v1.CommentaryPriority
import org.icpclive.autoanalyst.model.v1.ContestMetadata
import org.icpclive.autoanalyst.model.v1.ContestUpdate
import org.icpclive.autoanalyst.model.v1.Phase
import org.icpclive.autoanalyst.model.v1.Result
import org.icpclive.autoanalyst.model.v1.Run
import org.icpclive.autoanalyst.model.v1.Verdict
import org.icpclive.autoanalyst.model.v1.WorkerFrame
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.minutes

internal fun fixture(name: String): ContestUpdate = Json.decodeFromString(checkNotNull(RulesTest::class.java.getResource("/$name.v1.json")).readText())

class RulesTest {
    private val metadata = fixture("contest") as ContestMetadata
    private val contest = metadata.copy(teams = metadata.teams + metadata.teams.single().copy(id = "rival"))
    private val pending = fixture("run") as Run
    private val ac = pending.copy(result = Result.Icpc(Verdict("AC", false, true), false, false))
    private val wa = pending.copy(result = Result.Icpc(Verdict("WA", true, false), false, false))
    private val rival = ac.copy(id = "other", teamId = "rival", contestTimeMs = 540000)

    private fun evaluate(
        type: String,
        vararg inputs: ContestUpdate,
        settings: Map<String, String> = emptyMap(),
        committedThrough: Long = 0,
    ): List<AnalysisOutcome> = runBlocking {
        val engine = RuleEngine(listOf(RuleConfig(type, "v1", settings).configure("test")), committedThrough)
        val results = mutableListOf<AnalysisOutcome>()
        withContestState { apply ->
            inputs.forEachIndexed { index, event ->
                results += engine.apply(WorkerFrame.Update(index + 1L, event), apply(event))
            }
        }
        results
    }

    @Test
    fun statusTransitionsUseObservedPhasesAndRetainHistoryAcrossResume() {
        val type = "ContestStatusTransitions"
        val start = (contest.phase as Phase.Running).startedAt
        val before = contest.copy(phase = Phase.Before(null, start))
        val live = contest.copy(freezeTimeMs = 240.minutes.inWholeMilliseconds)
        val frozen = live.copy(phase = Phase.Running(start, start + 241.minutes, false))
        val over = frozen.copy(phase = Phase.Over(start, start + 300.minutes, start + 241.minutes))
        val final = over.copy(phase = Phase.Finalized(start, start + 300.minutes, start + 301.minutes, null))
        val inputs = arrayOf(before, live, ac, live, frozen, frozen, over, final)
        val results = evaluate(type, *inputs)
        val messages = results.map { it.candidates.single() }
        assertEquals(listOf(2L, 5L, 7L), results.map { it.sequence })
        assertEquals(listOf(4L, 5L), results[1].dependencies)
        assertEquals(listOf("contest:start", "contest:freeze", "contest:finish"), messages.map { it.logicalKey })
        assertEquals(listOf(0L, 14400000L, 18000000L), messages.map { it.contestTimeMs })
        assertEquals(listOf("Contest has started", "Scoreboard is now frozen until the end of the contest", "Contest is now over"), messages.map { it.message })
        assertTrue(messages.all { it.priority == CommentaryPriority.BREAKING && it.submissionIds.isEmpty() && it.teamIds.isEmpty() && it.problemIds.isEmpty() })
        assertEquals(results.drop(2), evaluate(type, *inputs, committedThrough = 5))
        assertEquals(listOf(messages.first(), messages.last()), evaluate(type, final).flatMap { it.candidates })
        val late = evaluate(type, frozen.copy(freezeTimeMs = null))
        assertEquals(241.minutes.inWholeMilliseconds, late.last().candidates.single().contestTimeMs)
    }

    @Test
    fun allTeamsMilestoneSurvivesResumeAndRestoresTheSameIdentityAfterRejudgement() {
        val type = "AllTeamsSolvedOneProblem"
        val second = contest.problems.single().copy(id = "second", label = "B", ordinal = 1)
        val two = contest.copy(problems = contest.problems + second)
        val first = ac.copy(contestTimeMs = 60000, testedTimeMs = 120000)
        val failed = rival.copy(contestTimeMs = 180000, testedTimeMs = 240000, result = wa.result)
        val solve = rival.copy(id = "final", problemId = second.id, contestTimeMs = 300000, testedTimeMs = 360000)
        val reversal = solve.copy(result = wa.result, testedTimeMs = 420000)
        val restored = solve.copy(testedTimeMs = 480000)
        val inputs = arrayOf(two, first, failed, solve, reversal, restored, restored)
        val results = evaluate(type, *inputs)
        assertEquals(listOf(1L, 4L, 5L, 6L), results.map { it.sequence })
        assertTrue(results.all { it.subject == "contest" })
        assertTrue(results[2].candidates.isEmpty())
        val messages = results.flatMap { it.candidates }
        assertEquals(listOf(360000L, 480000L), messages.map { it.contestTimeMs })
        assertTrue(messages.all { it.logicalKey == "contest" && it.submissionIds == listOf("final") })
        assertEquals("All teams have solved at least one problem", messages.first().message)
        assertEquals(results.drop(2), evaluate(type, *inputs, committedThrough = 4))
    }

    @Test
    fun problemCoverageUsesVisibleProblemsAndTheSameClosingRunOnReorderedReplay() {
        val type = "AllProblemsSolved"
        val extra = contest.problems.single().copy(id = "second", label = "B", ordinal = 1)
        val two = contest.copy(problems = contest.problems + extra)
        val first = ac.copy(contestTimeMs = 60000, testedTimeMs = 120000)
        val second = rival.copy(problemId = extra.id)
        val simple = evaluate(type, contest, first, rival).flatMap { it.candidates }.single()
        assertEquals(120000L, simple.contestTimeMs)
        assertEquals("All problems have now been solved", simple.message)
        assertEquals(CommentaryPriority.BREAKING, simple.priority)
        val closing = evaluate(type, two, first, second).last().candidates.single()
        assertEquals(listOf(second.id), closing.submissionIds)
        assertEquals(closing, evaluate(type, two, second, first).last().candidates.single())
        val hidden = two.copy(problems = listOf(two.problems.first(), extra.copy(isHidden = true)))
        val changes = evaluate(type, two, first, hidden, two)
        assertEquals(simple, changes[1].candidates.single())
        assertTrue(changes.last().candidates.isEmpty())
        assertTrue(evaluate(type, two, first, second.copy(isHidden = true)).flatMap { it.candidates }.isEmpty())
        val single = contest.copy(teams = contest.teams.map { it.copy(isHidden = it.id == "rival") })
        assertEquals(1, evaluate("AllTeamsSolvedOneProblem", single, first).flatMap { it.candidates }.size)
    }

    @Test
    fun rejectsMatchLegacyMessagesAndUsePostVerdictRank() {
        val type = "RejectedSubmissions"
        val first = wa.copy(contestTimeMs = 60000, testedTimeMs = 120000)
        val ce = Result.Icpc(Verdict("CE", false, false), false, false)
        val second = wa.copy(id = "second", contestTimeMs = 180000, testedTimeMs = 240000, result = ce)
        val other = rival.copy(contestTimeMs = 300000, testedTimeMs = 360000)
        val waiting = pending.copy(id = "waiting", contestTimeMs = 420000)
        val re = Result.Icpc(Verdict("RE", true, false), false, false)
        val last = wa.copy(id = "last", contestTimeMs = 480000, testedTimeMs = 480000, result = re)
        val inputs = arrayOf(contest, first, second, other, waiting, last, last)
        val results = evaluate(type, *inputs, settings = mapOf("normalRankThreshold" to "1"))
        val messages = results.flatMap { it.candidates }
        assertEquals(listOf(120000L, 240000L, 480000L), messages.map { it.contestTimeMs })
        assertEquals(
            listOf(
                "{team:007} fails its first attempt on {problem:bridges} due to WA",
                "{team:007} fails again on {problem:bridges} due to (CE). Previous attempts: WA",
                "{team:007} fails again on {problem:bridges} due to RE. Previous attempts: WA (CE) (pending)",
            ),
            messages.map { it.message },
        )
        assertEquals(listOf(CommentaryPriority.NORMAL, CommentaryPriority.NORMAL, CommentaryPriority.LOW), messages.map { it.priority })
        assertTrue(messages.all { it.tags == listOf("rejected") })
        val resumed = evaluate(type, *inputs, committedThrough = 5, settings = mapOf("normalRankThreshold" to "1"))
        assertEquals(results.takeLast(1), resumed)
    }

    @Test
    fun rejectHistoryIsTeamWideStrictlyEarlierAndReconcilesAnAcceptance() {
        val type = "RejectedSubmissions"
        val second = contest.problems.single().copy(id = "second", label = "B", ordinal = 1)
        val two = contest.copy(problems = contest.problems + second)
        val later = wa.copy(id = "later", problemId = second.id, contestTimeMs = 600000)
        val sameTime = later.copy(id = "tie", result = ac.result)
        val hidden = wa.copy(id = "hidden", contestTimeMs = 1, isHidden = true)
        val results = evaluate(type, two, hidden, sameTime, wa, later, later.copy(result = ac.result), later)
        assertEquals(listOf("submission:s-001", "submission:later", "submission:later"), results.flatMap { it.candidates }.map { it.logicalKey })
        assertEquals("{team:007} fails again on {problem:second} due to WA. Previous attempts: WA", results.last().candidates.single().message)
        assertTrue(results.single { it.sequence == 6L }.candidates.isEmpty())
        assertTrue(evaluate(type, two, ac, later).flatMap { it.candidates }.isEmpty())
        assertTrue(evaluate(type, two, ac).single().candidates.isEmpty())
    }

    @Test
    fun rejudgementReevaluatesBothFirstSolveSubjectsAndRestoresStableKeys() {
        val results = evaluate("ProblemFirstSolved", contest, ac, ac, rival, wa, ac)
        assertEquals(listOf(2L, 4L, 5L, 5L, 6L, 6L), results.map { it.sequence })
        assertEquals(listOf("submission:s-001", "submission:other", "submission:s-001"), results.flatMap { it.candidates }.map { it.logicalKey })
        assertEquals(listOf("submission:other", "submission:s-001", "submission:other"), results.filter { it.candidates.isEmpty() }.map { it.subject })
        assertEquals(results.first().candidates, results.last().candidates)
        val promoted = results.single { it.sequence == 5L && it.subject == "submission:other" }
        assertEquals(listOf(1L, 4L, 5L), promoted.dependencies)
        assertEquals(rival.contestTimeMs, promoted.candidates.single().contestTimeMs)
        assertEquals(results, evaluate("ProblemFirstSolved", contest, ac, ac, rival, wa, ac))
        val resumed = evaluate("ProblemFirstSolved", contest, ac, ac, rival, wa, ac, committedThrough = 4)
        assertEquals(results.drop(2), resumed)
    }

    @Test
    fun earlierSolveArrivingLateDisplacesFirstSolveWithoutInventingAnotherRankChange() {
        val first = evaluate("ProblemFirstSolved", contest, rival, ac)
        val revisions = first.filter { it.sequence == 3L }.associateBy { it.subject }
        assertTrue(revisions.getValue("submission:other").candidates.isEmpty())
        assertEquals("submission:s-001", revisions.getValue("submission:s-001").candidates.single().logicalKey)
        val ranking = evaluate("RankingChange", contest, rival, ac)
        assertEquals(listOf("other", "s-001"), ranking.flatMap { it.candidates }.flatMap { it.submissionIds })
    }

    @Test
    fun laterSolveExtendsAnExistingLead() {
        val next = contest.problems.single().copy(id = "second", label = "B", ordinal = 1)
        val two = contest.copy(problems = contest.problems + next)
        val results = evaluate("RankingChange", two, ac, ac.copy(id = "last", problemId = next.id, contestTimeMs = 600000))
        val message = results.last().candidates.single().message
        assertContains(message, "extends its lead")
        assertContains(message, "2 problems")
    }

    @Test
    fun rankingChangesFollowSolvedTransitionsAndIgnoreRedundantAcceptances() {
        val settings = mapOf("breakingPrioRanks" to "1", "normalPrioRanks" to "2")
        val repeat = rival.copy(id = "repeat", contestTimeMs = 600000)
        val results = evaluate("RankingChange", contest, ac, rival, repeat, rival.copy(result = wa.result), repeat.copy(result = wa.result), settings = settings)
        assertEquals(listOf(1, 1, 0, 0, 1), results.map { it.candidates.size })
        val candidates = results.flatMap { it.candidates }
        assertEquals(listOf(CommentaryPriority.BREAKING, CommentaryPriority.NORMAL, CommentaryPriority.BREAKING), candidates.map { it.priority })
        assertContains(candidates[1].message, "runner-up")
        assertContains(candidates.last().message, "rejudged")
        assertEquals("submission:repeat:lost", candidates.last().logicalKey)
    }

    @Test
    fun predictionIsHistoricalAndRequiresAFirstPendingObservation() {
        val results = evaluate("RankPredictor", contest, rival, pending, pending.copy(result = Result.Pending(0.8, false)), wa)
        val candidate = results.single().candidates.single()
        assertEquals("submission:s-001", candidate.logicalKey)
        assertContains(candidate.message, "lead the competition")
        assertEquals(listOf("submission"), candidate.tags)
        assertTrue(evaluate("RankPredictor", contest, wa).isEmpty())
        val duplicate = pending.copy(id = "second", contestTimeMs = 430000)
        assertTrue(evaluate("RankPredictor", contest, pending, duplicate).last().candidates.isEmpty())
        assertContains(evaluate("RankPredictor", contest, ac, duplicate).single().candidates.single().message, "already having solved")
    }

    @Test
    fun freezeUsesSubmissionTimeAndOnlyAnnouncesEligibleSubmissions() {
        val frozen = contest.copy(freezeTimeMs = pending.contestTimeMs)
        val settings = mapOf("rankThreshold" to "1", "freezeRankThreshold" to "2")
        val ahead = rival.copy(contestTimeMs = 60000)
        assertTrue(evaluate("RankPredictor", contest, ahead, pending, settings = settings).single().candidates.isEmpty())
        val frozenNotice = evaluate("RankPredictor", frozen, ahead, pending, settings = settings).single().candidates.single()
        assertEquals(CommentaryPriority.LOW, frozenNotice.priority)
        assertEquals("{team:007} submitted a solution for {problem:bridges}", frozenNotice.message)
        assertTrue(evaluate("RankPredictor", frozen, ahead, pending, settings = mapOf("rankThreshold" to "1")).single().candidates.isEmpty())
    }

    @Test
    fun hiddenSubmissionsProduceNoClaims() {
        val hidden = contest.copy(teams = contest.teams.map { it.copy(isHidden = true) })
        for (type in listOf("ProblemFirstSolved", "RankingChange", "RankPredictor")) {
            assertTrue(evaluate(type, hidden, pending, ac).flatMap { it.candidates }.isEmpty())
        }
    }
}
