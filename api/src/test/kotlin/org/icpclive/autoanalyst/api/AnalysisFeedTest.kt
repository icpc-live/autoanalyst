package org.icpclive.autoanalyst.api

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.encodeToJsonElement
import org.icpclive.autoanalyst.model.v1.AnalysisFrame
import org.icpclive.autoanalyst.model.v1.AnalystNote
import org.icpclive.autoanalyst.model.v1.CommentaryPriority
import org.icpclive.autoanalyst.model.v1.ContestMetadata
import org.icpclive.autoanalyst.model.v1.Invalidation
import org.icpclive.autoanalyst.model.v1.NoteWrite
import org.icpclive.autoanalyst.model.v1.Run
import org.icpclive.autoanalyst.model.v1.ScoreboardWrite
import org.icpclive.autoanalyst.model.v1.WorkerHeartbeat
import org.icpclive.autoanalyst.model.v1.WorkerRegistration
import org.jdbi.v3.core.JdbiException
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue

@Tag("integration")
class AnalysisFeedTest {
    @TempDir
    lateinit var directory: Path

    private val contest = "practice"
    private val note = NoteWrite("create", "Ada", AnalystNote("Watch #t2", 435000))
    private fun TestDatabase.open() = Database.open(DatabaseConfig(name, "postgres", directory.resolve("unused"), port = port), Secret("test"))

    private suspend fun AnalysisFeed.replay(after: Long = 0): List<AnalysisFrame> = withTimeout(5000) {
        val upper = checkNotNull(head())
        val frames = mutableListOf<AnalysisFrame>()
        flow { stream(after, upper) { emit(it) } }.first { page ->
            frames.addAll(decode(page))
            frames.last() is AnalysisFrame.SyncComplete
        }
        frames
    }

    private fun decode(page: String) = page.lineSequence().filter { it.isNotBlank() }.map { Json.decodeFromString<AnalysisFrame>(it) }.toList()

    @Test
    fun laterWriterCannotPublishPastUncommittedPosition() = runBlocking {
        TestDatabase().open().use { database ->
            val staged = GenerationStore(database, contest).stage(referenceSource(directory).replay())
            val feed = AnalysisFeed(database, contest)
            assertNull(feed.head())
            database.activate(contest, staged)
            val previous = checkNotNull(feed.head())
            val notes = CommentaryStore(database, contest)
            val holding = CompletableDeferred<Int>()
            val release = CountDownLatch(1)
            val first = async {
                database.transaction { handle ->
                    AnalysisJournal(handle, contest).record { AnalysisFrame.Workers(it, Invalidation.INVALIDATE) }
                    holding.complete(handle.createQuery("SELECT pg_backend_pid()").mapTo(Int::class.java).one())
                    check(release.await(10, TimeUnit.SECONDS))
                }
            }
            val pid = holding.await()
            val second = async { notes.write(null, note) }
            try {
                // Wait for PostgreSQL to confirm lock contention before reading.
                suspend fun blocked() = database.transaction { handle ->
                    handle.createQuery("SELECT EXISTS (SELECT 1 FROM pg_stat_activity WHERE :pid = ANY(pg_blocking_pids(pid)))")
                        .bind("pid", pid).mapTo(Boolean::class.java).one()
                }
                withTimeout(5000) { while (!blocked()) delay(10) }
                assertEquals(previous, feed.head())
                assertTrue(notes.list().isEmpty())
            } finally {
                release.countDown()
            }
            first.await()
            val created = second.await()
            assertEquals(
                listOf(AnalysisFrame.Workers(previous + 1, Invalidation.INVALIDATE), AnalysisFrame.Revision(previous + 2, created), AnalysisFrame.SyncComplete(previous + 2)),
                feed.replay(previous),
            )
        }
    }

    @Test
    fun failedInsertRollsBackNoteAndBothPositionsAndRetriesAreIdempotent() = runBlocking {
        val db = TestDatabase()
        db.open().use { database ->
            database.activate(contest, GenerationStore(database, contest).stage(referenceSource(directory).replay()))
            val feed = AnalysisFeed(database, contest)
            val notes = CommentaryStore(database, contest)
            val previous = checkNotNull(feed.head())
            db.execute("ALTER TABLE analysis_event ADD CONSTRAINT fail_note CHECK (payload->>'type' <> 'commentary')")
            assertFailsWith<JdbiException> { notes.write(null, note) }
            assertEquals(previous, feed.head())
            assertTrue(notes.list().isEmpty())
            db.execute("ALTER TABLE analysis_event DROP CONSTRAINT fail_note")
            val created = notes.write(null, note)
            assertEquals(created, notes.write(null, note))
            val edited = notes.write(created.id, NoteWrite("priority", "Ada", checkNotNull(note.note).copy(priority = CommentaryPriority.BREAKING), 1))
            val withdrawn = notes.write(created.id, NoteWrite("retract", "Ada", null, 2))
            val events = feed.replay(previous)
            assertEquals(listOf(created, edited, withdrawn), events.filterIsInstance<AnalysisFrame.Revision>().map { it.data })
            assertEquals(AnalysisFrame.SyncComplete(previous + 3), events.last())
            assertEquals(
                listOf(1L, 2L),
                database.transaction { handle ->
                    handle.createQuery("SELECT external_sequence FROM commentary_revision WHERE external_sequence IS NOT NULL ORDER BY external_sequence").mapTo(Long::class.java).list()
                },
            )
        }
    }

    @Test
    fun multiPageReplayKeepsItsBoundaryWhenANoteArrivesAndRejectsMissingHistory() = runBlocking {
        val db = TestDatabase()
        db.open().use { database ->
            val events = normalize(referenceSource(directory).replay())
            val store = GenerationStore(database, contest)
            val active = database.activate(contest, store.stage(events))
            val run = events.map { it.data }.filterIsInstance<Run>().first()
            store.append(active, List(300) { Observation(run.copy(id = "added-$it")) })
            val feed = AnalysisFeed(database, contest)
            val upper = checkNotNull(feed.head())
            val frames = mutableListOf<AnalysisFrame>()
            withTimeout(5000) {
                flow { feed.stream(0, upper) { emit(it) } }.first { page ->
                    if (frames.isEmpty()) {
                        assertTrue(decode(page).size < upper)
                        CommentaryStore(database, contest).write(null, note)
                    }
                    frames.addAll(decode(page))
                    frames.last() is AnalysisFrame.Revision
                }
            }
            assertEquals((1L..upper + 1).toList(), frames.filterIsInstance<AnalysisFrame.Event>().map { it.sequence })
            assertEquals(AnalysisFrame.SyncComplete(upper), frames[frames.lastIndex - 1])
            assertEquals(1, frames.count { it is AnalysisFrame.SyncComplete })
            db.execute("DELETE FROM analysis_event WHERE sequence = 129")
            assertFailsWith<IllegalStateException> { feed.replay() }
            Unit
        }
    }

    @Test
    fun metadataChangesRemoveAndRestoreRunsAndRetriesDoNotInvalidateAgain() = runBlocking {
        TestDatabase().open().use { database ->
            val events = normalize(referenceSource(directory).replay())
            val generations = GenerationStore(database, contest)
            val staged = generations.stage(events)
            val active = database.activate(contest, staged)
            val feed = AnalysisFeed(database, contest)
            val initial = feed.replay()
            assertEquals(fixture("analysis-scoreboard"), Json.encodeToJsonElement<AnalysisFrame>(initial.filterIsInstance<AnalysisFrame.Standings>().single()))
            assertEquals(fixture("analysis-sync"), Json.encodeToJsonElement(initial.last()))
            val previous = checkNotNull(feed.head())
            val workers = WorkerStore(database, contest, emptyList())
            val registration = WorkerRegistration("board", "launch", true, emptyList())
            val session = workers.register(registration).sessionId
            workers.register(registration)
            repeat(2) { workers.heartbeat("board", WorkerHeartbeat(session, active.id, active.throughSequence)) }
            val board = checkNotNull(ActiveContest(database, contest).read { scoreboard() }).copy(revision = 2)
            repeat(2) { ScoreboardStore(database, contest).write(active.id, ScoreboardWrite("board", session, board)) }
            repeat(2) { workers.release("board", session) }
            val updates = feed.replay(previous)
            assertEquals(3, updates.count { it is AnalysisFrame.Workers })
            assertEquals(2, updates.filterIsInstance<AnalysisFrame.Standings>().single().revision)
            val before = checkNotNull(feed.head())
            val info = events.map { it.data }.filterIsInstance<ContestMetadata>().last()
            val hidden = info.copy(problems = info.problems.map { it.copy(isHidden = true) })
            // The source may still have a staged handle just after cutover.
            val next = generations.append(staged, listOf(Observation(hidden)))
            val restored = generations.append(next, listOf(Observation(info)))
            val run = events.map { it.data }.filterIsInstance<Run>().first()
            val current = generations.append(restored, listOf(Observation(run.copy(isHidden = true))))
            val changes = feed.replay(before)
            assertEquals(listOf(hidden.visible(), info.visible()), changes.filterIsInstance<AnalysisFrame.State>().map { it.data.contest })
            assertEquals(listOf("101", "102", "103", run.id), changes.filterIsInstance<AnalysisFrame.Removed>().map { it.submissionId })
            assertEquals(listOf("101", "102", "103"), changes.filterIsInstance<AnalysisFrame.Submission>().map { it.data.id })
            assertEquals(current, changes.filterIsInstance<AnalysisFrame.Head>().single().generation)
        }
    }
}
