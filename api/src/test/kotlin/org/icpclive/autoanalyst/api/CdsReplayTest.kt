package org.icpclive.autoanalyst.api

import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.icpclive.autoanalyst.adapter.toLive
import org.icpclive.autoanalyst.adapter.toModel
import org.icpclive.autoanalyst.model.v1.Phase
import org.icpclive.autoanalyst.model.v1.Result
import org.icpclive.cds.InfoUpdate
import org.icpclive.cds.RunUpdate
import org.icpclive.cds.settings.toFlow
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import kotlin.io.path.writeText
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs

class CdsReplayTest {
    @Test
    fun nativeClicsReadsReferenceContest(@TempDir directory: Path) = runBlocking {
        val feed = requireNotNull(CdsReplayTest::class.java.getResource("/contest.ndjson"))
        directory.resolve("contest.ndjson").writeText(feed.readText())
        val file = directory.resolve("settings.json")
        file.writeText(
            """{"type":"clics","feeds":[{"source":"contest.ndjson","contestId":"practice","eventFeedPath":"","eventFeedName":""}]}""",
        )
        val source = IngestionConfig(file).load(directory.resolve("api.yaml"))
        val updates = withTimeout(10_000) { source.settings.toFlow().toList() }
        val contest = updates.filterIsInstance<InfoUpdate>().last().toModel()
        assertEquals(contest, contest.toLive().toModel())
        assertIs<Phase.Finalized>(contest.phase)
        assertEquals(18_000_000L, contest.durationMs)
        assertEquals(14_400_000L, contest.freezeTimeMs)
        assertEquals(1_200_000L, contest.penaltyPerWrongAttemptMs)
        assertEquals("bridges", contest.problems.single().id)
        assertEquals("A", contest.problems.single().label)
        val runs = updates.filterIsInstance<RunUpdate>().map { it.toModel() }.associateBy { it.id }
        assertEquals(
            mapOf("101" to "WA", "102" to "AC", "103" to "AC"),
            runs.mapValues {
                val run = it.value
                assertEquals(run, run.toLive().toModel())
                assertEquals("bridges", run.problemId)
                assertIs<Result.Icpc>(run.result).verdict.shortName
            },
        )
    }
}
