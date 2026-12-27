package org.icpclive.autoanalyst.api

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import org.icpclive.autoanalyst.model.v1.Scoreboard
import org.icpclive.autoanalyst.model.v1.ScoreboardReceipt
import org.icpclive.autoanalyst.model.v1.ScoreboardWrite
import org.icpclive.autoanalyst.model.v1.WorkerRegistration
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull

@Tag("integration")
class ScoreboardStoreTest {
    @TempDir
    lateinit var directory: Path

    private fun TestDatabase.open() = Database.open(DatabaseConfig(name, "postgres", directory.resolve("unused"), port = port), Secret("test"))

    @Test
    fun onlyMonotonicCompleteSnapshotsSurviveRestartAndReplacement() = runBlocking {
        val db = TestDatabase()
        val events = referenceSource(directory).replay()
        val expected = Json.decodeFromString<Scoreboard>(checkNotNull(javaClass.getResource("/contracts/v1/scoreboard.json")).readText())
        val request = db.open().use { database ->
            val generation = GenerationStore(database, "practice").stage(events)
            val owner = WorkerStore(database, "practice", listOf("main")).register(WorkerRegistration("main", "first", true, emptyList()))
            val write = ScoreboardWrite("main", owner.sessionId, expected)
            val store = ScoreboardStore(database, "practice")
            assertEquals(ScoreboardReceipt(1, generation.throughSequence), store.write(generation.id, write))
            write
        }
        db.open().use { database ->
            val store = ScoreboardStore(database, "practice")
            val id = expected.generationId
            assertEquals(expected, store.read(id))
            assertEquals(ScoreboardReceipt(1, 5), store.write(id, request))
            val next = expected.copy(revision = 2, contestTimeMs = expected.contestTimeMs - 60_000)
            assertEquals(ScoreboardReceipt(2, 5), store.write(id, request.copy(snapshot = next)))
            assertFailsWith<ScoreboardConflict> { store.write(id, request) }
            assertFailsWith<ScoreboardConflict> { store.write(id, request.copy(snapshot = next.copy(revision = 3, throughSequence = 4))) }
            for (bad in listOf(
                next.copy(throughSequence = 6),
                next.copy(generationId = id + 1),
                next.copy(rows = next.rows + next.rows),
                next.copy(rows = next.rows.map { it.copy(problems = emptyList()) }),
            )) {
                assertFailsWith<InvalidScoreboard> { store.write(id, request.copy(snapshot = bad.copy(revision = 3))) }
            }
            assertEquals(next, store.read(id))
            val replacement = GenerationStore(database, "practice").stage(events.take(1))
            assertFailsWith<ObsoleteGeneration> { store.write(id, request.copy(snapshot = next)) }
            assertNull(store.read(replacement.id))
        }
    }
}
