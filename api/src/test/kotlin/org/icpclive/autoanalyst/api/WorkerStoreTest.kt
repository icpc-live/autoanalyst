package org.icpclive.autoanalyst.api

import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import org.icpclive.autoanalyst.model.v1.RuleAssignment
import org.icpclive.autoanalyst.model.v1.WorkerHeartbeat
import org.icpclive.autoanalyst.model.v1.WorkerRegistration
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

@Tag("integration")
class WorkerStoreTest {
    @TempDir
    lateinit var directory: Path

    private fun TestDatabase.open() = Database.open(DatabaseConfig(name, "postgres", directory.resolve("unused"), port = port), Secret("test"))
    private val rule = RuleAssignment("sample", "v1", "a".repeat(64))
    private val main = WorkerRegistration("main", "request-1", true, listOf(rule))

    @Test
    fun lateHeartbeatIsVisibleWithoutTransferringOwnership() = runBlocking {
        val db = TestDatabase()
        db.open().use { database ->
            val store = WorkerStore(database, "test", listOf("main"), java.time.Duration.ofSeconds(2))
            val session = store.register(main)
            db.execute("UPDATE worker_session SET last_heartbeat_at = clock_timestamp() - interval '5 seconds'")
            assertTrue(store.directory().sessions.single().heartbeatOverdue)
            assertFailsWith<WorkerConflict> { store.register(main.copy(registrationId = "retry")) }
            store.heartbeat("main", WorkerHeartbeat(session.sessionId))
            assertTrue(!store.directory().sessions.single().heartbeatOverdue)
        }
    }

    @Test
    fun registrationRetriesAndRetiredSessionsSurviveRestart() = runBlocking {
        val db = TestDatabase()
        val original = db.open().use { WorkerStore(it, "test", listOf("main")).register(main) }
        db.open().use { database ->
            val store = WorkerStore(database, "test", listOf("main"))
            assertEquals(original, store.register(main))
            assertFailsWith<WorkerConflict> { store.register(main.copy(scoreboard = false)) }
            assertFailsWith<WorkerConflict> { store.register(main.copy(registrationId = "duplicate", scoreboard = false, rules = emptyList())) }
            val transfer = main.copy(workerId = "new", registrationId = "request-2", replaceSessionId = original.sessionId)
            val replacement = store.register(transfer)
            assertEquals(replacement, store.register(transfer))
            assertFailsWith<WorkerConflict> { store.register(transfer.copy(registrationId = "late")) }
            assertFailsWith<WorkerConflict> { store.heartbeat("main", WorkerHeartbeat(original.sessionId)) }
            assertFailsWith<WorkerConflict> { store.register(main) }
            store.release("main", original.sessionId)
            assertEquals(listOf(replacement), store.directory().sessions)
            store.release("new", replacement.sessionId)
            assertFailsWith<WorkerConflict> { store.register(transfer) }
            assertTrue(store.directory().sessions.isEmpty())
        }
    }

    @Test
    fun concurrentClaimsRespectRuleIdentityAndScoreboardOwnership() = runBlocking {
        TestDatabase().open().use { database ->
            val store = WorkerStore(database, "test", emptyList())
            val owners = (1..6).map { i ->
                async {
                    try {
                        store.register(WorkerRegistration("w$i", "r$i", false, listOf(rule.copy(version = "v$i"))))
                    } catch (_: WorkerConflict) {
                        null
                    }
                }
            }.awaitAll()
            val owner = owners.filterNotNull().single()
            val scores = store.register(main.copy(rules = emptyList()))
            val attempt = main.copy(workerId = "other", registrationId = "another", replaceSessionId = owner.sessionId)
            assertFailsWith<WorkerConflict> { store.register(attempt) }
            assertEquals(setOf(scores, owner), store.directory().sessions.toSet())
            val isolated = WorkerStore(database, "other", emptyList()).register(main)
            assertNotEquals(scores.sessionId, isolated.sessionId)
        }
    }

    @Test
    fun heartbeatTracksObservedPositionWithinTheCurrentGeneration() = runBlocking {
        val input = referenceSource(directory).replay()
        TestDatabase().open().use { database ->
            val store = WorkerStore(database, "test", emptyList())
            val id = store.register(main).sessionId
            assertEquals(0, store.heartbeat("main", WorkerHeartbeat(id)).receivedThrough)
            val generations = GenerationStore(database, "test")
            val first = generations.stage(input)
            val progress = WorkerHeartbeat(id, first.id, first.throughSequence)
            assertFailsWith<WorkerConflict> { store.heartbeat("other", progress) }
            assertFailsWith<InvalidWorkerRequest> { store.heartbeat("main", progress.copy(receivedThrough = first.throughSequence + 1)) }
            store.heartbeat("main", progress)
            assertEquals(first.throughSequence, store.heartbeat("main", progress.copy(receivedThrough = 0)).receivedThrough)
            val second = generations.stage(input.take(1))
            assertFailsWith<ObsoleteGeneration> { store.heartbeat("main", progress) }
            assertEquals(0, store.heartbeat("main", WorkerHeartbeat(id, second.id)).receivedThrough)
        }
    }
}
