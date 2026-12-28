package org.icpclive.autoanalyst.api

import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import org.icpclive.autoanalyst.adapter.ScoringState
import org.icpclive.autoanalyst.adapter.withContestState
import org.icpclive.autoanalyst.model.v1.CheckpointWrite
import org.icpclive.autoanalyst.model.v1.Generation
import org.icpclive.autoanalyst.model.v1.GenerationState
import org.icpclive.autoanalyst.model.v1.Run
import org.icpclive.autoanalyst.model.v1.ScoreboardWrite
import org.icpclive.autoanalyst.model.v1.SequenceRange
import org.icpclive.autoanalyst.model.v1.WorkerHeartbeat
import org.icpclive.autoanalyst.model.v1.WorkerRegistration
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import java.time.Duration
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Clock

private val owner = WorkerRegistration("score", "start", true, emptyList())

private suspend fun Database.score(contest: String, generation: Generation, session: String, revision: Long = 1) {
    withContestState { apply ->
        var state: ScoringState? = null
        for (frame in GenerationStore(this, contest).page(generation, 0)) state = apply(frame.data)
        val board = checkNotNull(state).snapshot(generation.id, generation.throughSequence, revision, Clock.System.now())
        ScoreboardStore(this, contest).write(generation.id, ScoreboardWrite(owner.workerId, session, board))
    }
}

internal suspend fun Database.activate(contest: String, generation: Generation, required: List<String> = emptyList()): Generation {
    val workers = WorkerStore(this, contest, required)
    val session = workers.register(owner.copy(registrationId = "start-${generation.id}")).sessionId
    score(contest, generation, session)
    val active = checkNotNull(Activation(this, contest, required, Duration.ofSeconds(10)).tryActivate())
    workers.release(owner.workerId, session)
    return active
}

@Tag("integration")
class ActivationTest {
    @TempDir
    lateinit var directory: Path

    private fun TestDatabase.open() = Database.open(DatabaseConfig(name, "postgres", directory.resolve("unused"), port = port), Secret("test"))

    @Test
    fun replacementFencesOldWorkersAndDrainsConcurrentInputAfterRecoveredCheckpoint() = runBlocking {
        val db = TestDatabase()
        val contest = "practice"
        val events = normalize(referenceSource(directory).replay())
        db.open().use { database ->
            val initial = GenerationStore(database, contest)
            val old = database.activate(contest, initial.stage(events))
            val previousBoard = checkNotNull(ActiveContest(database, contest).read { scoreboard() })
            // A forced reconstruction must not read or trust the broken prefix.
            db.execute("DELETE FROM generation_event WHERE generation_id = ${old.id} AND sequence = 2")
            assertFailsWith<IllegalStateException> { initial.stage(events) }
            val store = GenerationStore(database, contest, rebuild = true)
            val staged = store.stage(events)
            val workers = WorkerStore(database, contest, listOf("main"))
            val registration = WorkerRegistration("main", "original", false, emptyList())
            val required = workers.register(registration).sessionId
            val lagging = workers.register(WorkerRegistration("extra", "lagging", false, emptyList())).sessionId
            val score = workers.register(owner).sessionId
            val analysis = AnalysisStore(database, contest)
            val activation = Activation(database, contest, listOf("main"), Duration.ofSeconds(10))
            val checkpoint = CheckpointWrite(required, SequenceRange(1, 5), emptyList())
            assertFailsWith<ObsoleteGeneration> { analysis.complete(old.id, "main", checkpoint) }
            assertFailsWith<ObsoleteGeneration> { workers.heartbeat("main", WorkerHeartbeat(required, old.id, 5)) }
            assertFailsWith<ObsoleteGeneration> {
                ScoreboardStore(database, contest).write(old.id, ScoreboardWrite("score", score, previousBoard.copy(revision = 2)))
            }
            val run = events[1].data as Run
            fun input(id: String) = listOf(Observation(run.copy(id = id)))
            val pending = store.append(staged, input("before"))
            database.score(contest, pending, score)
            assertNull(activation.tryActivate())
            val next = workers.register(registration.copy(registrationId = "restart", replaceSessionId = required))
            assertFailsWith<WorkerConflict> { analysis.complete(staged.id, "main", checkpoint) }
            val retry = checkpoint.copy(sessionId = next.sessionId)
            val receipt = analysis.complete(staged.id, "main", retry)
            assertEquals(receipt, analysis.complete(staged.id, "main", retry))
            val switch = async { checkNotNull(activation.tryActivate()) }
            val concurrent = async { store.append(pending, input("during")) }
            switch.await()
            val updated = store.append(concurrent.await(), input("after"))
            assertEquals(GenerationState.ACTIVE, updated.state)
            assertEquals(listOf("before", "during", "after"), store.page(updated, 5).map { (it.data as Run).id })
            assertEquals(GenerationState.RETIRED, store.generation(old.id)?.state)
            assertEquals(8, analysis.complete(updated.id, "extra", CheckpointWrite(lagging, SequenceRange(1, 8), emptyList())).committedThrough)
            assertEquals(updated, activation.tryActivate())
        }
    }

    @Test
    fun activationRequiresCurrentOwnerAndContiguousDurableWorkFromLiveRequiredSessions() = runBlocking {
        val db = TestDatabase()
        db.open().use { database ->
            val generation = GenerationStore(database, "practice").stage(referenceSource(directory).replay())
            val required = listOf("main")
            val workers = WorkerStore(database, "practice", required)
            val main = workers.register(WorkerRegistration("main", "main", false, emptyList())).sessionId
            val analysis = AnalysisStore(database, "practice")
            val activation = Activation(database, "practice", required, Duration.ofSeconds(10))
            suspend fun complete(from: Long, to: Long) = analysis.complete(
                generation.id,
                "main",
                CheckpointWrite(main, SequenceRange(from, to), emptyList()),
            )
            workers.heartbeat("main", WorkerHeartbeat(main, generation.id, 5))
            complete(2, 5)
            val scorer = workers.register(owner).sessionId
            database.score("practice", generation.copy(throughSequence = 4), scorer)
            assertNull(activation.tryActivate())
            database.score("practice", generation, scorer, 2)
            assertNull(activation.tryActivate())
            val next = workers.register(owner.copy(registrationId = "next", replaceSessionId = scorer))
            complete(1, 1)
            assertNull(activation.tryActivate())
            database.score("practice", generation, next.sessionId, 3)
            db.execute("UPDATE worker_session SET last_heartbeat_at = now() - interval '1 minute' WHERE worker_id = 'main'")
            assertNull(activation.tryActivate())
            assertNull(ActiveContest(database, "practice").read { scoreboard() })
            workers.heartbeat("main", WorkerHeartbeat(main))
            val active = generation.copy(state = GenerationState.ACTIVE)
            assertEquals(active, activation.tryActivate())
            workers.release("main", main)
            assertEquals(active, activation.tryActivate())
        }
    }

    @Test
    fun concurrentCutoverAndAppendPreserveOneOrderedLogAcrossRestart() = runBlocking {
        val db = TestDatabase()
        val events = normalize(referenceSource(directory).replay())
        val active = db.open().use { database ->
            val store = GenerationStore(database, "practice")
            val staged = store.stage(events.take(3))
            val pending = store.append(staged, events.subList(3, 4))
            assertEquals(staged.copy(bufferedCount = 1), pending)
            assertEquals(pending, store.stage(events.take(4)))
            assertTrue(store.page(pending, 3).isEmpty())
            val workers = WorkerStore(database, "practice", emptyList())
            val scorer = workers.register(owner).sessionId
            database.score("practice", pending, scorer)
            val activation = Activation(database, "practice", emptyList(), Duration.ofSeconds(10))
            val cutover = async { checkNotNull(activation.tryActivate()) }
            val append = async { store.append(pending, events.drop(4)) }
            assertTrue(cutover.await().throughSequence in 4L..5L)
            append.await()
            val current = store.generations().single()
            assertEquals(staged.copy(state = GenerationState.ACTIVE, throughSequence = 5), current)
            assertEquals(events.drop(3).map { it.data }, store.page(current, 3).map { it.data })
            assertEquals(3L, ActiveContest(database, "practice").read { scoreboard() }?.throughSequence)
            current
        }
        db.open().use { database ->
            val store = GenerationStore(database, "practice")
            assertEquals(active, store.stage(events))
            assertEquals(listOf(active), store.generations())
            val run = events.map { it.data }.filterIsInstance<Run>().first()
            store.append(active, listOf(Observation(run.copy(isHidden = true))))
            val view = ActiveContest(database, "practice")
            assertTrue(checkNotNull(view.read { submissions() }).none { it.id == run.id })
            assertTrue(checkNotNull(view.read { history(run.id) }).isEmpty())
            val replacement = store.stage(events.dropLast(1))
            assertEquals(listOf(replacement.id, active.id), store.generations().map { it.id })
            assertEquals(active.id, view.read { state().generation.id })
            assertFailsWith<ObsoleteGeneration> { store.append(active, events.takeLast(1)) }
            Unit
        }
    }
}
