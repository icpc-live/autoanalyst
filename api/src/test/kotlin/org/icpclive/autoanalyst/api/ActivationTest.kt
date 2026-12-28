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
    val session = workers.register(owner).sessionId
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
            assertFailsWith<IllegalStateException> { store.stage(events.dropLast(1)) }
            assertEquals(listOf(active), store.generations())
            val run = events.map { it.data }.filterIsInstance<Run>().first()
            store.append(active, listOf(Observation(run.copy(isHidden = true))))
            val view = ActiveContest(database, "practice")
            assertTrue(checkNotNull(view.read { submissions() }).none { it.id == run.id })
            assertTrue(checkNotNull(view.read { history(run.id) }).isEmpty())
        }
    }
}
