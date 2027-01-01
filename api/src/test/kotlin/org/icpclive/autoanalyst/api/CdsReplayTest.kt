package org.icpclive.autoanalyst.api

import kotlinx.coroutines.runBlocking
import org.icpclive.autoanalyst.model.v1.ContestMetadata
import org.icpclive.autoanalyst.model.v1.ContestUpdate
import org.icpclive.autoanalyst.model.v1.Phase
import org.icpclive.autoanalyst.model.v1.Result
import org.icpclive.autoanalyst.model.v1.Run
import org.icpclive.cds.tunning.TuningRule
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import kotlin.io.path.readText
import kotlin.io.path.writeText
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNull

internal fun referenceSource(directory: Path): Ingestion {
    for (name in listOf("contest.ndjson", "settings.json")) {
        val file = requireNotNull(CdsReplayTest::class.java.getResource("/$name"))
        directory.resolve(name).writeText(file.readText())
    }
    return IngestionConfig(directory.resolve("settings.json")).load(directory.resolve("api.yaml"))
}

internal fun verifyReferenceState(reference: List<ContestUpdate>, updates: List<ContestUpdate>) {
    val expected = reference.filterIsInstance<ContestMetadata>().last()
    val actual = updates.filterIsInstance<ContestMetadata>().last()
    assertEquals(expected.name, actual.name)
    assertEquals(expected.durationMs, actual.durationMs)
    assertEquals(expected.freezeTimeMs, actual.freezeTimeMs)
    assertEquals(expected.penaltyPerWrongAttemptMs, actual.penaltyPerWrongAttemptMs)
    assertEquals(expected.teams.associate { it.id to it.name }, actual.teams.associate { it.id to it.name })
    assertEquals(expected.problems.associate { it.id to it.label }, actual.problems.associate { it.id to it.label })
    // PCMS does not report the time at which testing finished.
    fun runs(input: List<ContestUpdate>) = input.filterIsInstance<Run>().associate { it.id to it.copy(testedTimeMs = null) }
    assertEquals(runs(reference), runs(updates))
}

class CdsReplayTest {
    @Test
    fun appliesRulesInOrderAndReconcilesOnlyOnExplicitThaw(@TempDir directory: Path) = runBlocking {
        val settings = referenceSource(directory).settings
        val rules = TuningRule.listFromString(
            """[
              {"type":"overrideProblems","rules":{"bridges":{"displayName":"X"}}},
              {"type":"overrideProblems","rules":{"bridges":{"displayName":"Z"}}},
              {"type":"overrideContestSettings","freezeTimeSeconds":420}
            ]""",
        )
        val source = Ingestion(settings, rules)
        val events = source.replay()
        assertEquals("A", events.first().original!!.problems.single().label)
        val effective = events.first().data as ContestMetadata
        assertEquals("Z", effective.problems.single().label)
        assertEquals(420_000L, effective.freezeTimeMs)
        val runs = events.map { it.data }.filterIsInstance<Run>()
        assertIs<Result.Icpc>(runs.first().result)
        for (run in runs.drop(1)) {
            assertEquals(Result.Pending(0.0, false), run.result)
            assertNull(run.testedTimeMs)
        }
        val file = directory.resolve("contest.ndjson")
        file.writeText(file.readText().replace("\"ended\":", "\"thawed\":\"2024-04-18T15:00:30Z\",\"ended\":"))
        val history = source.replay().map { it.data }.filterIsInstance<Run>().filter { it.id == "102" }
        assertEquals(2, history.size)
        assertIs<Result.Pending>(history.first().result)
        assertEquals("AC", assertIs<Result.Icpc>(history.last().result).verdict.shortName)
    }

    @Test
    fun rejectsMissingSubmissionTimeBeforeReplay(@TempDir directory: Path) = runBlocking<Unit> {
        val source = referenceSource(directory)
        val file = directory.resolve("contest.ndjson")
        file.writeText(file.readText().replace("\"contest_time\":\"0:07:00\",", ""))
        assertFailsWith<IllegalStateException> { source.replay() }
    }

    @Test
    fun nativeClicsReadsReferenceContest(@TempDir directory: Path) = runBlocking {
        val source = referenceSource(directory)
        val updates = source.replay().map { it.data }
        val contest = updates.filterIsInstance<ContestMetadata>().last()
        assertIs<Phase.Finalized>(contest.phase)
        assertEquals(18_000_000L, contest.durationMs)
        assertEquals(14_400_000L, contest.freezeTimeMs)
        assertEquals(1_200_000L, contest.penaltyPerWrongAttemptMs)
        assertEquals("bridges", contest.problems.single().id)
        assertEquals("A", contest.problems.single().label)
        val runs = updates.filterIsInstance<Run>().associateBy { it.id }
        assertEquals(
            mapOf("101" to "WA", "102" to "AC", "103" to "AC"),
            runs.mapValues {
                val run = it.value
                assertEquals("bridges", run.problemId)
                assertIs<Result.Icpc>(run.result).verdict.shortName
            },
        )
    }
}
