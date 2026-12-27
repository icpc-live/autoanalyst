package org.icpclive.autoanalyst.api

import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import org.icpclive.autoanalyst.model.v1.ContestMetadata
import org.icpclive.autoanalyst.model.v1.ContestUpdate
import org.icpclive.autoanalyst.model.v1.GenerationState
import org.icpclive.autoanalyst.model.v1.Result
import org.icpclive.autoanalyst.model.v1.Run
import org.icpclive.cds.tunning.TuningRule
import org.jdbi.v3.core.statement.UnableToExecuteStatementException
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue

@Tag("integration")
class GenerationStoreTest {
    @TempDir
    lateinit var directory: Path

    private fun TestDatabase.open() = Database.open(DatabaseConfig(name, "postgres", directory.resolve("unused"), port = port), Secret("test"))

    @Test
    fun tuningIdentityAndOriginalMetadataSurviveReplay() = runBlocking {
        val settings = referenceSource(directory).settings
        val rule = """{"type":"overrideProblems","rules":{"bridges":{"displayName":"X"}}}"""
        val source = Ingestion(settings, TuningRule.listFromString("[$rule]"))
        val same = Ingestion(settings, TuningRule.listFromString("[  $rule  ]"))
        val different = Ingestion(settings, TuningRule.listFromString("[$rule, $rule]"))
        TestDatabase().open().use { database ->
            suspend fun stage(input: Ingestion) = GenerationStore(database, "test", input.plan).stage(input.replay())
            val first = stage(source)
            assertEquals(first, stage(same))
            val second = stage(different)
            assertTrue(first.id != second.id)
            val labels = database.transaction {
                it.createQuery(
                    """SELECT original_metadata #>> '{problems,0,label}', payload #>> '{problems,0,label}', tuning_hash
                       FROM generation_event e JOIN generation g ON g.id = e.generation_id AND g.contest_id = e.contest_id
                       WHERE e.generation_id = :id AND sequence = 1""",
                ).bind("id", second.id).map { row, _ -> List(3) { index -> row.getString(index + 1) } }.one()
            }
            assertEquals(listOf("A", "X", different.plan.hash), labels)
        }
    }

    @Test
    fun changesAreOrderedAndCurrentStateMatchesReplay() = runBlocking {
        val source = referenceSource(directory).replay().map { it.data }
        val metadata = source.filterIsInstance<ContestMetadata>().first()
        val runs = source.filterIsInstance<Run>()
        val ac = runs.single { it.id == "102" }
        val pending = ac.copy(result = Result.Pending(0.0, false), testedTimeMs = null)
        val wa = ac.copy(result = runs.single { it.id == "101" }.result)
        val changes = listOf(metadata, metadata, pending, pending, ac, ac, wa, wa).map { Observation(it) }
        TestDatabase().open().use { database ->
            val store = GenerationStore(database, "test")
            val generation = store.stage(changes)
            val replay = store.page(generation, 0)
            assertEquals(listOf(1L, 2L, 3L, 4L), replay.map { it.sequence })
            assertEquals(listOf(metadata, pending, ac, wa), replay.map { it.data })
            val current = database.transaction {
                it.createQuery("SELECT payload FROM generation_state WHERE contest_id = 'test' ORDER BY sequence")
                    .map { row, _ -> Json.decodeFromString<ContestUpdate>(row.getString("payload")) }.list()
            }
            assertEquals(listOf(metadata, wa), current)
            val other = GenerationStore(database, "other")
            assertNull(other.generation(generation.id))
            assertTrue(other.generations().isEmpty())
            val replacement = store.stage(changes.dropLast(2))
            assertEquals(GenerationState.ABORTED, store.generation(generation.id)?.state)
            assertEquals(replacement, store.generations().first())
            assertEquals(3L, replacement.throughSequence)
        }
    }

    @Test
    fun doesNotStoreFrozenVerdictsEvenWhenTheFeedEnds() = runBlocking {
        val source = referenceSource(directory).replay()
        val ac = source.map { it.data }.filterIsInstance<Run>().single { it.id == "102" }
        val freeze = source.map { it.data }.filterIsInstance<ContestMetadata>().first().freezeTimeMs!!
        val late = ac.copy(id = "late", contestTimeMs = freeze - 1, testedTimeMs = freeze + 100)
        val frozen = ac.copy(id = "frozen", contestTimeMs = freeze, testedTimeMs = freeze + 100)
        TestDatabase().open().use { database ->
            val store = GenerationStore(database, "test")
            val generation = store.stage(source + listOf(Observation(late), Observation(frozen)))
            val frames = store.page(generation, 0)
            assertEquals(late, frames[frames.lastIndex - 1].data)
            assertEquals(frozen.copy(result = Result.Pending(0.0, false), testedTimeMs = null), frames.last().data)
        }
    }

    @Test
    fun rollbackPreservesPreviousCandidateAndRetryIsIdempotentAcrossPages() = runBlocking<Unit> {
        val source = referenceSource(directory).replay()
        val run = source.first { it.data is Run }.data as Run
        val larger = source + (1..300).map { Observation(run.copy(id = "extra-$it")) }
        val db = TestDatabase()
        db.open().use { database ->
            val store = GenerationStore(database, "test")
            val original = store.stage(source)
            db.execute("ALTER TABLE generation_event ADD CONSTRAINT fail_batch CHECK (submission_id <> 'extra-250')")
            assertFailsWith<UnableToExecuteStatementException> { store.stage(larger) }
            assertEquals(listOf(original), store.generations())
            assertEquals(source.map { it.data }, store.page(original, 0).map { it.data })
            db.execute("ALTER TABLE generation_event DROP CONSTRAINT fail_batch")
            val concurrent = List(2) { async { store.stage(larger) } }.awaitAll()
            val staged = concurrent.distinct().single()
            assertEquals(2, store.generations().size)
            assertEquals(larger.size.toLong(), staged.throughSequence)
            assertEquals(larger.last().data, store.page(staged, staged.throughSequence - 1).single().data)
            db.execute("DELETE FROM generation_event WHERE generation_id = ${staged.id} AND sequence = 2")
            assertFailsWith<IllegalStateException> { store.page(staged, 0) }
        }
    }
}
