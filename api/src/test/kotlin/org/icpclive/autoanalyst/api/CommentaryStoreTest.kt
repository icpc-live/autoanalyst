package org.icpclive.autoanalyst.api

import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import org.icpclive.autoanalyst.model.v1.AnalysisCandidate
import org.icpclive.autoanalyst.model.v1.AnalysisOutcome
import org.icpclive.autoanalyst.model.v1.AnalysisWrite
import org.icpclive.autoanalyst.model.v1.AnalystNote
import org.icpclive.autoanalyst.model.v1.CheckpointWrite
import org.icpclive.autoanalyst.model.v1.CommentaryPriority
import org.icpclive.autoanalyst.model.v1.ContestMetadata
import org.icpclive.autoanalyst.model.v1.GenerationState
import org.icpclive.autoanalyst.model.v1.NoteWrite
import org.icpclive.autoanalyst.model.v1.ResultRef
import org.icpclive.autoanalyst.model.v1.RuleAssignment
import org.icpclive.autoanalyst.model.v1.RuleCompletion
import org.icpclive.autoanalyst.model.v1.Run
import org.icpclive.autoanalyst.model.v1.SequenceRange
import org.icpclive.autoanalyst.model.v1.WorkerRegistration
import org.jdbi.v3.core.statement.UnableToExecuteStatementException
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import java.time.Duration
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

@Tag("integration")
class CommentaryStoreTest {
    @TempDir
    lateinit var directory: Path

    private val contest = "practice"
    private val rule = RuleAssignment("first", "v1", "a".repeat(64))
    private val owner = WorkerRegistration("main", "launch", false, listOf(rule))
    private val first = AnalysisCandidate(
        "submission:102",
        425000,
        "{team:2} solved {problem:bridges}",
        listOf("2"),
        listOf("bridges"),
        listOf("102"),
    )
    private val note = NoteWrite("create", "Ada", AnalystNote("Watch #t2 on #pA", 440000, listOf("102")))
    private fun TestDatabase.open() = Database.open(DatabaseConfig(name, "postgres", directory.resolve("unused"), port = port), Secret("test"))

    private suspend fun Database.positions() = transaction { handle ->
        handle.createQuery("SELECT external_sequence FROM commentary_revision WHERE external_sequence IS NOT NULL ORDER BY external_sequence")
            .mapTo(Long::class.java).list()
    }

    private fun write(session: String, sequence: Long, subject: String, vararg items: AnalysisCandidate) = AnalysisWrite("main", session, AnalysisOutcome(sequence, rule, subject, listOf(1, sequence), items.toList()))

    private fun checkpoint(session: String, from: Long, through: Long, vararg results: ResultRef) = CheckpointWrite(
        session,
        SequenceRange(from, through),
        listOf(RuleCompletion(rule.ruleId, results.toList())),
    )

    @Test
    fun activationCommitsOnlyFinalCandidatesAndRollsBackWithPublicationFailure() = runBlocking {
        val db = TestDatabase()
        db.open().use { database ->
            val generations = GenerationStore(database, contest)
            val staged = generations.stage(referenceSource(directory).replay())
            val session = WorkerStore(database, contest, emptyList()).register(owner).sessionId
            val analysis = AnalysisStore(database, contest)
            val store = CommentaryStore(database, contest)
            suspend fun submit(sequence: Long, subject: String, vararg candidates: AnalysisCandidate) = analysis.submit(staged.id, write(session, sequence, subject, *candidates))
            val final = submit(5, "first", first)
            val intermediate = submit(3, "first", first.copy(message = "Transient"))
            val transient = submit(2, "other", first.copy(logicalKey = "other"))
            val removed = submit(4, "other")
            analysis.complete(staged.id, "main", checkpoint(session, 1, 5, final, intermediate, transient, removed))
            assertFailsWith<ContestNotActive> { store.list() }
            assertFailsWith<ContestNotActive> { store.write(null, note) }
            assertTrue(database.positions().isEmpty())

            db.execute("ALTER TABLE commentary_revision ADD CONSTRAINT fail_first CHECK (external_sequence <> 1)")
            assertFailsWith<UnableToExecuteStatementException> { database.activate(contest, staged, listOf("main")) }
            assertEquals(GenerationState.STAGED, generations.generations().single().state)
            assertTrue(database.positions().isEmpty())
            db.execute("ALTER TABLE commentary_revision DROP CONSTRAINT fail_first")
            val activation = Activation(database, contest, listOf("main"), Duration.ofSeconds(10))
            assertNotNull(activation.tryActivate())
            assertNotNull(activation.tryActivate())
            val item = store.list(true).single()
            assertEquals(first.message, item.content.message)
            assertEquals(first.logicalKey, item.logicalKey)
            assertEquals(listOf(item), store.history(item.id))
            assertEquals(listOf(1L), database.positions())
        }
    }

    @Test
    fun liveReplacementsCorrectRetractAndRestoreOnlyTheirSubjectEvenOutOfOrder() = runBlocking {
        val events = normalize(referenceSource(directory).replay())
        TestDatabase().open().use { database ->
            val generations = GenerationStore(database, contest)
            val staged = generations.stage(events.take(1))
            val active = database.activate(contest, staged)
            val run = events[1].data as Run
            generations.append(active, events.drop(1) + (6..10).map { Observation(run.copy(id = "more-$it")) })
            val session = WorkerStore(database, contest, emptyList()).register(owner).sessionId
            val analysis = AnalysisStore(database, contest)
            val store = CommentaryStore(database, contest)
            suspend fun submit(sequence: Long, vararg candidates: AnalysisCandidate) = analysis.submit(active.id, write(session, sequence, "solve", *candidates))
            val other = first.copy(logicalKey = "other")
            submit(3, first, other)
            val initial = store.list().first { it.logicalKey == first.logicalKey }
            val neighbor = store.list().first { it.logicalKey == "other" }
            val prediction = first.copy(logicalKey = "prediction")
            analysis.submit(active.id, write(session, 4, "pending", prediction))
            val human = store.write(null, note)
            val corrected = first.copy(message = "Corrected")
            submit(5, corrected)
            submit(5, corrected)
            submit(6, corrected)
            assertTrue(store.get(neighbor.id).content.retracted)
            assertEquals(2, store.get(initial.id).revision)
            submit(8)
            submit(7, first)
            val retracted = store.get(initial.id)
            assertTrue(retracted.content.retracted)
            assertTrue(retracted.content.message.startsWith("Correction"))
            assertEquals(listOf("102"), retracted.content.submissionIds)
            assertEquals(setOf(human.id, store.list().single { it.logicalKey == "prediction" }.id), store.list().map { it.id }.toSet())
            submit(9, first)
            val history = store.history(initial.id)
            assertEquals(listOf(1L, 2L, 3L, 4L), history.map { it.revision })
            assertEquals(initial.content, history.last().content)
            assertTrue(history.all { it.enteredFeedAt == initial.enteredFeedAt })
            assertEquals((1L..8L).toList(), database.positions())
        }
    }

    @Test
    fun missingScopeStaysUnverifiedUntilALateWorkerSuppliesEvidence() = runBlocking {
        val input = normalize(referenceSource(directory).replay())
        TestDatabase().open().use { database ->
            val generations = GenerationStore(database, contest)
            val initial = generations.stage(input)
            val workers = WorkerStore(database, contest, emptyList())
            val session = workers.register(owner).sessionId
            val analysis = AnalysisStore(database, contest)
            val notes = CommentaryStore(database, contest)
            val original = analysis.submit(initial.id, write(session, 3, "solve", first))
            analysis.complete(initial.id, "main", checkpoint(session, 1, 5, original))
            database.activate(contest, initial)
            val confirmed = notes.list().single()
            val human = notes.write(null, note)
            val omitted = generations.stage(input.take(2))
            analysis.complete(omitted.id, "main", checkpoint(session, 1, 2))
            database.activate(contest, omitted)
            val uncertain = notes.get(confirmed.id)
            assertTrue(uncertain.unverified)
            assertEquals(confirmed.content, uncertain.content)
            assertEquals(human, notes.get(human.id))
            val restored = generations.stage(input)
            val delayed = analysis.submit(restored.id, write(session, 3, "solve", first))
            database.activate(contest, restored)
            assertEquals(uncertain, notes.get(confirmed.id))
            repeat(2) { analysis.complete(restored.id, "main", checkpoint(session, 1, 5, delayed)) }
            val current = notes.get(confirmed.id)
            assertFalse(current.unverified)
            assertEquals(confirmed.enteredFeedAt, current.enteredFeedAt)
            assertEquals(listOf(false, true, false), notes.history(confirmed.id).map { it.unverified })
            assertEquals(listOf(1L, 2L), database.positions())
        }
    }

    @Test
    fun optionalWorkerClosesGapWithoutOverwritingLiveOrPublishingTemporaryClaims() = runBlocking {
        val events = normalize(referenceSource(directory).replay())
        TestDatabase().open().use { database ->
            val generations = GenerationStore(database, contest)
            val staged = generations.stage(events.take(4))
            val session = WorkerStore(database, contest, emptyList()).register(owner).sessionId
            val analysis = AnalysisStore(database, contest)
            val store = CommentaryStore(database, contest)
            val temporary = analysis.submit(staged.id, write(session, 3, "solve", first))
            val pending = analysis.submit(staged.id, write(session, 4, "predict", first.copy(logicalKey = "pending")))
            analysis.complete(staged.id, "main", checkpoint(session, 3, 4, temporary, pending))
            val active = database.activate(contest, staged)
            assertTrue(store.list().isEmpty())
            generations.append(active, events.drop(4))
            analysis.submit(staged.id, write(session, 5, "solve"))
            repeat(2) { analysis.complete(staged.id, "main", checkpoint(session, 1, 2)) }
            assertEquals("pending", store.list(true).single().logicalKey)
            assertEquals(listOf(1L), database.positions())
        }
    }

    @Test
    fun ruleUpgradeCanWithdrawAClaimWithoutNewContestInput() = runBlocking {
        TestDatabase().open().use { database ->
            val generation = GenerationStore(database, contest).stage(referenceSource(directory).replay())
            val workers = WorkerStore(database, contest, listOf("main"))
            val initial = workers.register(owner)
            val analysis = AnalysisStore(database, contest)
            val ref = analysis.submit(generation.id, write(initial.sessionId, 3, "solve", first))
            analysis.complete(generation.id, "main", checkpoint(initial.sessionId, 1, 5, ref))
            database.activate(contest, generation, listOf("main"))
            val store = CommentaryStore(database, contest)
            val original = store.list().single()
            val upgraded = rule.copy(version = "v2")
            val replacement = workers.register(owner.copy(registrationId = "upgrade", rules = listOf(upgraded), replaceSessionId = initial.sessionId))
            val empty = write(replacement.sessionId, 3, "solve")
            analysis.submit(generation.id, empty.copy(outcome = empty.outcome.copy(rule = upgraded)))
            assertEquals(original, store.get(original.id))
            analysis.complete(generation.id, "main", checkpoint(replacement.sessionId, 1, 5, ref))
            val updated = store.get(original.id)
            assertTrue(updated.content.retracted)
            assertFalse(updated.content.message.contains("rejudg"))
            assertEquals(original.enteredFeedAt, updated.enteredFeedAt)
            assertEquals(listOf(1L, 2L), database.positions())
        }
    }

    @Test
    fun humanWritesSerializeAndRetriesSurviveRestart() = runBlocking {
        val events = referenceSource(directory).replay()
        val db = TestDatabase()
        val saved = db.open().use { database ->
            database.activate(contest, GenerationStore(database, contest).stage(events))
            val store = CommentaryStore(database, contest)
            val created = List(6) { async { store.write(null, note) } }.awaitAll().distinct().single()
            assertNotNull(created.enteredFeedAt)
            val edit = note.copy(requestId = "priority", note = checkNotNull(note.note).copy(priority = CommentaryPriority.BREAKING), expectedRevision = 1)
            assertEquals(2, store.write(created.id, edit).revision)
            assertEquals(listOf(1L), database.positions())
            val attempts = List(2) { i ->
                async {
                    try {
                        store.write(created.id, edit.copy(requestId = "change-$i", note = AnalystNote("Edit $i", 440000), expectedRevision = 2))
                    } catch (_: NoteConflict) {
                        null
                    }
                }
            }.awaitAll()
            assertEquals(3, attempts.filterNotNull().single().revision)
            assertEquals(listOf(1L, 2L), database.positions())
            store.history(created.id)
        }
        db.open().use { database ->
            val store = CommentaryStore(database, contest)
            assertEquals(saved.first(), store.write(null, note))
            assertEquals(saved, store.history(saved.first().id))
            assertEquals(saved.last(), store.list().single())
            database.activate("other", GenerationStore(database, "other").stage(events))
            val other = CommentaryStore(database, "other")
            assertFailsWith<UnknownCommentary> { other.get(saved.first().id) }
            assertFalse(other.write(null, note).id == saved.first().id)
        }
    }

    @Test
    fun referenceConversionPreservesOpaqueIdsAndRejectsUnknownOrAmbiguousReferences() = runBlocking {
        val metadata = referenceSource(directory).replay().first().data as ContestMetadata
        val team = metadata.teams.first().copy(id = "007-a")
        val problem = metadata.problems.single().copy(label = "AA")
        val info = metadata.copy(teams = listOf(team), problems = listOf(problem))
        val refs = CommentaryReferences(info)
        val content = refs.human(AnalystNote("#t007-a, #pAA and {team:007-a} on {problem:bridges}", 0))
        assertEquals(listOf("007-a"), content.teamIds)
        assertEquals(listOf("bridges"), content.problemIds)
        assertEquals("#t007-a, #pAA and #t007-a on #pAA", content.analystMessage)
        val adjacent = AnalystNote("a{team:007-a} and {problem:bridges}-only", 0)
        assertEquals(adjacent.message, refs.human(adjacent).analystMessage)
        for (text in listOf("#pA", "#t007", "{team:7}", "{problem:AA}")) {
            assertFailsWith<InvalidNote> { refs.human(AnalystNote(text, 0)) }
        }
        val ambiguous = CommentaryReferences(info.copy(problems = listOf(problem, problem.copy(id = "duplicate"))))
        assertFailsWith<InvalidNote> { ambiguous.human(AnalystNote("#pAA", 0)) }
        assertEquals("{problem:bridges}", ambiguous.human(AnalystNote("{problem:bridges}", 0)).analystMessage)
    }
}
