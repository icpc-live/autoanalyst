package org.icpclive.autoanalyst.api

import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import org.icpclive.autoanalyst.model.v1.AnalysisCandidate
import org.icpclive.autoanalyst.model.v1.AnalysisHistoryRequest
import org.icpclive.autoanalyst.model.v1.AnalysisOutcome
import org.icpclive.autoanalyst.model.v1.AnalysisWrite
import org.icpclive.autoanalyst.model.v1.CheckpointWrite
import org.icpclive.autoanalyst.model.v1.ResultRef
import org.icpclive.autoanalyst.model.v1.RuleAssignment
import org.icpclive.autoanalyst.model.v1.RuleCompletion
import org.icpclive.autoanalyst.model.v1.Scoreboard
import org.icpclive.autoanalyst.model.v1.ScoreboardWrite
import org.icpclive.autoanalyst.model.v1.SequenceRange
import org.icpclive.autoanalyst.model.v1.WorkerHeartbeat
import org.icpclive.autoanalyst.model.v1.WorkerProgress
import org.icpclive.autoanalyst.model.v1.WorkerRegistration
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

@Tag("integration")
class AnalysisStoreTest {
    @TempDir
    lateinit var directory: Path

    private fun TestDatabase.open() = Database.open(DatabaseConfig(name, "postgres", directory.resolve("unused"), port = port), Secret("test"))
    private val first = RuleAssignment("first", "v1", "a".repeat(64))
    private val other = RuleAssignment("other", "v1", "b".repeat(64))
    private val worker = WorkerRegistration("main", "launch", false, listOf(first, other))

    private fun write(session: String, rule: RuleAssignment, sequence: Long, subject: String) = AnalysisWrite(
        "main",
        session,
        AnalysisOutcome(sequence, rule, subject, listOf(1), emptyList()),
    )

    private fun checkpoint(session: String, from: Long, through: Long, vararg writes: AnalysisWrite) = CheckpointWrite(
        session,
        SequenceRange(from, through),
        worker.rules.map { rule ->
            RuleCompletion(rule.ruleId, writes.filter { it.outcome.rule == rule }.map { ResultRef(it.outcome.sequence, it.outcome.subject) })
        },
    )

    @Test
    fun snapshotReceiptsSurviveAdvanceAndOnlyTheCurrentOwnerCanRecoverMatchingResults() = runBlocking {
        val events = normalize(referenceSource(directory).replay())
        TestDatabase().open().use { database ->
            val generations = GenerationStore(database, "practice")
            val initial = generations.stage(events.take(3))
            val workers = WorkerStore(database, "practice", emptyList())
            val store = AnalysisStore(database, "practice")
            val session = workers.register(worker).sessionId
            val request = AnalysisHistoryRequest(session, first)
            fun snapshot(id: String, key: Char, candidates: List<AnalysisCandidate>) = AnalysisWrite(
                "main",
                session,
                AnalysisOutcome(3, first, "submission:$id", listOf(1, 3), candidates, 3, key.toString().repeat(64)),
            )
            val positive = snapshot("102", 'a', listOf(AnalysisCandidate("submission:102", 420000, "A small fix.")))
            val negative = snapshot("101", 'b', emptyList())
            assertFailsWith<InvalidWorkerRequest> { store.submit(initial.id, snapshot("bad", 'g', emptyList())) }
            val ref = store.submit(initial.id, positive)
            store.submit(initial.id, negative)
            // The ordinary partial result must remain private during activation.
            val ordinary = write(session, other, 2, "other")
            store.submit(initial.id, ordinary.copy(outcome = ordinary.outcome.copy(candidates = positive.outcome.candidates)))
            database.activate("practice", initial)
            val journal = CommentaryStore(database, "practice")
            assertEquals(first.ruleId, journal.list().single().ruleId)
            generations.append(initial, events.drop(3))
            assertEquals(ref, store.submit(initial.id, positive))
            assertFailsWith<InputAdvanced> { store.submit(initial.id, snapshot("late", 'c', emptyList())) }
            val history = store.history(initial.id, "main", request)
            assertEquals(listOf(ResultRef(3, "submission:101"), ref), history.receipts)
            assertEquals(listOf(negative.outcome.candidates, positive.outcome.candidates), history.reusable.map { it.candidates })
            val replacement = GenerationStore(database, "practice", rebuild = true).stage(events)
            assertFailsWith<ObsoleteGeneration> { store.history(initial.id, "main", request) }
            assertEquals(history.copy(receipts = emptyList()), store.history(replacement.id, "main", request))
            val upgraded = first.copy(version = "v2")
            assertFailsWith<WorkerConflict> { store.history(replacement.id, "main", request.copy(rule = upgraded)) }
            val fresh = workers.register(worker.copy(registrationId = "upgrade", rules = listOf(upgraded), replaceSessionId = session))
            assertFailsWith<WorkerConflict> { store.history(replacement.id, "main", request) }
            assertEquals(emptyList(), store.history(replacement.id, "main", AnalysisHistoryRequest(fresh.sessionId, upgraded)).reusable)
        }
    }

    @Test
    fun finalSnapshotSurvivesReleaseBeforeActivation() = runBlocking {
        val events = referenceSource(directory).replay()
        TestDatabase().open().use { database ->
            val generation = GenerationStore(database, "practice").stage(events)
            val workers = WorkerStore(database, "practice", emptyList())
            val store = AnalysisStore(database, "practice")
            val session = workers.register(worker).sessionId
            val candidate = AnalysisCandidate("submission:102", 420000, "A small fix.")
            val outcome = AnalysisOutcome(3, first, candidate.logicalKey, listOf(1, 3), listOf(candidate), 5)
            val result = AnalysisWrite("main", session, outcome)
            store.submit(generation.id, result)
            store.complete(generation.id, "main", checkpoint(session, 1, 5, result))
            workers.release("main", session)
            database.activate("practice", generation)
            val journal = CommentaryStore(database, "practice")
            assertEquals(emptyList(), journal.list())
            val next = workers.register(worker.copy(registrationId = "resume"))
            val original = journal.list().single()
            assertEquals(first.ruleId, original.ruleId)
            workers.register(worker.copy(registrationId = "again", replaceSessionId = next.sessionId))
            assertEquals(original, journal.list().single())
        }
    }

    @Test
    fun outOfOrderRangesSurviveCrashBeforeAcknowledgement() = runBlocking {
        val db = TestDatabase()
        val input = referenceSource(directory).replay()
        val original = db.open().use { database ->
            val generation = GenerationStore(database, "practice").stage(input)
            val workers = WorkerStore(database, "practice", listOf("main"))
            val store = AnalysisStore(database, "practice")
            val session = workers.register(worker).sessionId
            val last = write(session, first, 5, "contest")
            val earlier = write(session, other, 3, "submission:102")
            workers.heartbeat("main", WorkerHeartbeat(session, generation.id, 5))
            store.submit(generation.id, last)
            val gap = store.complete(generation.id, "main", checkpoint(session, 4, 5, last))
            assertEquals(WorkerProgress(1, 5, 0, 5, listOf(SequenceRange(1, 3))), gap)
            assertEquals(gap, workers.directory().sessions.single().progress)
            // No output for the metadata update. Sequence 3 is stored but never acknowledged.
            val partial = store.complete(1, "main", checkpoint(session, 1, 1))
            assertEquals(WorkerProgress(1, 5, 1, 4, listOf(SequenceRange(2, 3))), partial)
            store.submit(1, earlier)
            session
        }
        db.open().use { database ->
            val workers = WorkerStore(database, "practice", listOf("main"))
            val store = AnalysisStore(database, "practice")
            val session = workers.register(worker.copy(registrationId = "restart", rules = worker.rules.reversed(), replaceSessionId = original)).sessionId
            assertEquals(1, workers.directory().sessions.single().progress?.committedThrough)
            assertFailsWith<WorkerConflict> { store.submit(1, write(original, other, 3, "submission:102")) }
            assertFailsWith<WorkerConflict> { store.complete(1, "main", checkpoint(original, 2, 2)) }
            val retry = write(session, other, 3, "submission:102")
            assertEquals(ResultRef(3, "submission:102"), store.submit(1, retry))
            val writes = listOf(checkpoint(session, 3, 3, retry), checkpoint(session, 2, 2))
            writes.map { async { store.complete(1, "main", it) } }.awaitAll()
            val complete = WorkerProgress(1, 5, 5, 0, emptyList())
            assertEquals(complete, workers.directory().sessions.single().progress)
            assertEquals(complete, store.complete(1, "main", writes.first()))
            assertEquals(2, database.transaction { it.createQuery("SELECT count(*) FROM analysis_result").mapTo(Int::class.java).one() })
            val upgraded = first.copy(version = "v2")
            val next = workers.register(worker.copy(registrationId = "upgrade", rules = listOf(upgraded), replaceSessionId = session))
            assertEquals(0, workers.directory().sessions.single().progress?.committedThrough)
            assertFailsWith<WorkerConflict> { store.submit(1, write(next.sessionId, first, 5, "contest")) }
            assertEquals(ResultRef(5, "contest"), store.submit(1, write(next.sessionId, upgraded, 5, "contest")))
        }
    }

    @Test
    fun eachResultIsImmutableAndEveryRuleMustAccountForItsSubjects() = runBlocking {
        val input = referenceSource(directory).replay()
        TestDatabase().open().use { database ->
            val generations = GenerationStore(database, "practice")
            val id = generations.stage(input).id
            val workers = WorkerStore(database, "practice", emptyList())
            val session = workers.register(worker).sessionId
            val store = AnalysisStore(database, "practice")
            val a = write(session, first, 3, "submission:102")
            val b = write(session, first, 3, "submission:101")
            val c = write(session, other, 3, "contest")
            val all = checkpoint(session, 3, 3, a, b, c)
            assertFailsWith<InvalidWorkerRequest> { store.submit(id, write(session, first, 6, "future")) }
            assertFailsWith<InvalidWorkerRequest> { store.complete(id, "main", checkpoint(session, 0, 3)) }
            assertFailsWith<InvalidWorkerRequest> { store.complete(id, "main", checkpoint(session, 1, 6)) }
            assertFailsWith<InvalidWorkerRequest> { store.complete(id, "main", all.copy(rules = all.rules.take(1))) }
            assertFailsWith<WorkerConflict> { store.submit(id, write(session, first.copy(configHash = other.configHash), 3, "other")) }
            store.submit(id, a)
            store.submit(id, c)
            assertFailsWith<IncompleteWork> { store.complete(id, "main", all) }
            assertFailsWith<IncompleteWork> { store.complete(id, "main", checkpoint(session, 3, 3)) }
            assertEquals(listOf(SequenceRange(1, 5)), workers.directory().sessions.single().progress?.incomplete)
            val changed = a.copy(outcome = a.outcome.copy(candidates = listOf(AnalysisCandidate("first", 420000, "Changed"))))
            assertFailsWith<AnalysisConflict> { store.submit(id, changed) }
            store.submit(id, b)
            assertEquals(listOf(SequenceRange(1, 2), SequenceRange(4, 5)), store.complete(id, "main", all).incomplete)
            assertEquals(ResultRef(3, a.outcome.subject), store.submit(id, a))
            assertFailsWith<AnalysisConflict> { store.submit(id, write(session, first, 3, "late")) }
            val replacement = generations.stage(input.take(1))
            assertFailsWith<ObsoleteGeneration> { store.complete(id, "main", all) }
            assertFailsWith<ObsoleteGeneration> { store.submit(id, a) }
            assertEquals(WorkerProgress(replacement.id, 1, 0, 1, listOf(SequenceRange(1, 1))), workers.directory().sessions.single().progress)
        }
    }

    @Test
    fun newInputReopensLagAndTransferredRulesReuseOnlyDurableOutcomes() = runBlocking {
        val events = normalize(referenceSource(directory).replay())
        TestDatabase().open().use { database ->
            val generations = GenerationStore(database, "practice")
            val initial = generations.stage(events.take(3))
            val id = initial.id
            val workers = WorkerStore(database, "practice", emptyList())
            val session = workers.register(worker).sessionId
            val store = AnalysisStore(database, "practice")
            val result = write(session, first, 3, "submission:102")
            store.submit(id, result)
            assertEquals(0, store.complete(id, "main", checkpoint(session, 1, 3, result)).lag)
            database.activate("practice", initial, listOf("main"))
            generations.append(initial, events.drop(3))
            val lagging = WorkerProgress(id, 5, 3, 2, listOf(SequenceRange(4, 5)))
            assertEquals(lagging, workers.directory().sessions.single().progress)

            val successor = workers.register(worker.copy(workerId = "next", registrationId = "move", replaceSessionId = session))
            assertEquals(0, workers.directory().sessions.single().progress?.committedThrough)
            val retry = result.copy(workerId = "next", sessionId = successor.sessionId)
            assertEquals(ResultRef(3, "submission:102"), store.submit(id, retry))
            val late = retry.copy(outcome = result.outcome.copy(subject = "late"))
            assertFailsWith<AnalysisConflict> { store.submit(id, late) }
            assertEquals(lagging, store.complete(id, "next", checkpoint(successor.sessionId, 1, 3, retry)))
        }
    }

    @Test
    fun combinedOwnerRequiresBothDurableResultsAndASnapshotCoveringTheRange() = runBlocking {
        TestDatabase().open().use { database ->
            val id = GenerationStore(database, "practice").stage(referenceSource(directory).replay()).id
            val workers = WorkerStore(database, "practice", emptyList())
            val session = workers.register(worker.copy(scoreboard = true)).sessionId
            val store = AnalysisStore(database, "practice")
            val result = write(session, first, 5, "contest")
            store.submit(id, result)
            val all = checkpoint(session, 1, 5, result)
            assertFailsWith<IncompleteWork> { store.complete(id, "main", all) }
            val board = Json.decodeFromString<Scoreboard>(checkNotNull(javaClass.getResource("/contracts/v1/scoreboard.json")).readText())
            val boards = ScoreboardStore(database, "practice")
            boards.write(id, ScoreboardWrite("main", session, board.copy(throughSequence = 4)))
            assertFailsWith<IncompleteWork> { store.complete(id, "main", all) }
            boards.write(id, ScoreboardWrite("main", session, board.copy(revision = 2)))
            assertEquals(0, workers.directory().sessions.single().progress?.committedThrough)
            assertEquals(5, store.complete(id, "main", all).committedThrough)
        }
    }
}
