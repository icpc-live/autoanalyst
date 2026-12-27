package org.icpclive.autoanalyst.api

import kotlinx.coroutines.runBlocking
import org.icpclive.autoanalyst.model.v1.ContestMetadata
import org.icpclive.autoanalyst.model.v1.Phase
import org.icpclive.autoanalyst.model.v1.Result
import org.icpclive.autoanalyst.model.v1.Run
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import kotlin.io.path.writeText
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs

internal fun referenceSource(directory: Path): Ingestion {
    for (name in listOf("contest.ndjson", "settings.json")) {
        val file = requireNotNull(CdsReplayTest::class.java.getResource("/$name"))
        directory.resolve(name).writeText(file.readText())
    }
    return IngestionConfig(directory.resolve("settings.json")).load(directory.resolve("api.yaml"))
}

class CdsReplayTest {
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
