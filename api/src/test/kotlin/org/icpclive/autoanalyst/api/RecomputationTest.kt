package org.icpclive.autoanalyst.api

import kotlinx.coroutines.runBlocking
import org.icpclive.autoanalyst.model.v1.AnalysisCandidate
import org.icpclive.autoanalyst.model.v1.AnalysisOutcome
import org.icpclive.autoanalyst.model.v1.AnalysisWrite
import org.icpclive.autoanalyst.model.v1.RecomputeAction
import org.icpclive.autoanalyst.model.v1.RecomputeBatch
import org.icpclive.autoanalyst.model.v1.RecomputeFinish
import org.icpclive.autoanalyst.model.v1.RecomputeRequest
import org.icpclive.autoanalyst.model.v1.RecomputeScope
import org.icpclive.autoanalyst.model.v1.RuleAssignment
import org.icpclive.autoanalyst.model.v1.Run
import org.icpclive.autoanalyst.model.v1.WorkerRegistration
import org.icpclive.autoanalyst.model.v1.target
import org.jdbi.v3.core.JdbiException
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

@Tag("integration")
class RecomputationTest {
    @TempDir lateinit var directory: Path
    private val contest = "practice"
    private val rule = RuleAssignment("RejectedSubmissions", "v1", "a".repeat(64))
    private val request = RecomputeRequest("job", listOf(rule), dryRun = false)
    private val live = WorkerRegistration("main", "launch", false, listOf(rule))
    private fun TestDatabase.open() = Database.open(DatabaseConfig(name, "postgres", directory.resolve("unused"), port = port), Secret("test"))

    private fun outcome(id: String, message: String): AnalysisOutcome {
        val key = "submission:$id"
        val team = if (id == "102") "2" else "1"
        val candidate = AnalysisCandidate(key, 180000, message, listOf(team), listOf("bridges"), listOf(id))
        val seq = if (id == "101") 2L else 3L
        return AnalysisOutcome(seq, rule, key, listOf(1, seq), listOf(candidate), 5)
    }

    private val first = outcome("101", "First")
    private val second = outcome("102", "Second")
    private val batch = RecomputeBatch(listOf(first, second))
    private val finish = RecomputeFinish(5, batch.outcomes.map { it.target() })

    @Test
    fun restartResumesPrivateStagingAndFailedApplicationRollsBackBothFeeds() = runBlocking {
        val db = TestDatabase()
        db.open().use { database ->
            database.activate(contest, GenerationStore(database, contest).stage(referenceSource(directory).replay()))
            val jobs = RecomputationStore(database, contest)
            jobs.register(request)
            jobs.stage("job", RecomputeBatch(listOf(first)))
            assertFailsWith<IncompleteWork> { jobs.finish("job", finish) }
            assertFailsWith<AnalysisConflict> { jobs.register(request.copy(dryRun = true)) }
            assertTrue(CommentaryStore(database, contest).list().isEmpty())
        }
        db.open().use { database ->
            val jobs = RecomputationStore(database, contest)
            val resumed = jobs.register(request)
            assertEquals(listOf(first.target()), resumed.staged)
            assertFailsWith<AnalysisConflict> { jobs.stage("job", RecomputeBatch(listOf(outcome("101", "changed")))) }
            jobs.stage("job", batch)
            val journal = CommentaryStore(database, contest)
            val feed = AnalysisFeed(database, contest)
            val external = ExternalCommentary(database, contest)
            val before = feed.head()
            db.execute("ALTER TABLE commentary_revision ADD CONSTRAINT fail_second CHECK (content->>'message' <> 'Second')")
            assertFailsWith<JdbiException> { jobs.finish("job", finish) }
            assertTrue(journal.list().isEmpty())
            assertEquals(before, feed.head())
            assertEquals(0, external.head())
            db.execute("ALTER TABLE commentary_revision DROP CONSTRAINT fail_second")
            val report = jobs.finish("job", finish)
            assertEquals(listOf(RecomputeAction.CREATE, RecomputeAction.CREATE), report.changes.map { it.action })
            assertEquals(report, jobs.finish("job", finish))
            assertEquals(report, jobs.register(request).report)
            assertEquals(2, external.head())
            assertEquals(listOf("First", "Second"), journal.list().map { it.content.message })
        }
    }

    @Test
    fun correctedRuleRetractsOnlyCoveredSubjectAndLateWorkerCannotReinstateIt() = runBlocking {
        TestDatabase().open().use { database ->
            val g = database.activate(contest, GenerationStore(database, contest).stage(referenceSource(directory).replay()))
            val workers = WorkerStore(database, contest, emptyList())
            val session = workers.register(live).sessionId
            val store = AnalysisStore(database, contest)
            for (result in batch.outcomes) store.submit(g.id, AnalysisWrite("main", session, result))
            val journal = CommentaryStore(database, contest)
            val original = journal.list()
            val jobs = RecomputationStore(database, contest)
            val fixed = rule.copy(version = "v2")
            val scoped = request.copy(rules = listOf(fixed), scope = RecomputeScope(180000, 420000, listOf("1"), listOf("bridges")))
            jobs.register(scoped)
            assertFailsWith<InvalidWorkerRequest> { jobs.stage("job", RecomputeBatch(listOf(second.copy(rule = fixed)))) }
            assertFailsWith<InvalidWorkerRequest> { jobs.stage("job", RecomputeBatch(listOf(first))) }
            jobs.stage("job", RecomputeBatch(listOf(first.copy(rule = fixed, candidates = emptyList()))))
            val report = jobs.finish("job", RecomputeFinish(5, listOf(first.target())))
            assertEquals(RecomputeAction.RETRACT, report.changes.single().action)
            assertEquals(original.first().content, report.changes.single().previous)
            assertTrue(report.changes.single().proposed.retracted)
            store.submit(g.id, AnalysisWrite("main", session, first.copy(sequence = 4)))
            workers.register(live.copy(registrationId = "replace", replaceSessionId = session))
            assertEquals(listOf(original.last()), journal.list())
            val withdrawn = journal.get(original.first().id)
            assertTrue(withdrawn.content.retracted)
            assertEquals(original.first().enteredFeedAt, withdrawn.enteredFeedAt)
            assertEquals(2, withdrawn.revision)
        }
    }

    @Test
    fun interveningLiveResultsOtherJobsAndNewOwnersAreFencedPerSubject() = runBlocking {
        TestDatabase().open().use { database ->
            val generation = database.activate(contest, GenerationStore(database, contest).stage(referenceSource(directory).replay()))
            val workers = WorkerStore(database, contest, emptyList())
            val session = workers.register(live).sessionId
            val jobs = RecomputationStore(database, contest)
            fun result(id: String) = request.copy(jobId = id)
            for (id in listOf("job", "overlap")) {
                jobs.register(result(id))
                jobs.stage(id, batch)
            }
            AnalysisStore(database, contest).submit(generation.id, AnalysisWrite("main", session, outcome("101", "Live")))
            val report = jobs.finish("job", finish)
            assertEquals(listOf(first.target()), report.conflicts)
            assertEquals(second.subject, report.changes.single().logicalKey)
            assertEquals(finish.subjects, jobs.finish("overlap", finish).conflicts)
            val newer = outcome("102", "Updated")
            jobs.register(result("owner"))
            jobs.stage("owner", RecomputeBatch(listOf(newer)))
            workers.register(live.copy(registrationId = "new", replaceSessionId = session))
            assertEquals(listOf(second.target()), jobs.finish("owner", RecomputeFinish(5, listOf(second.target()))).conflicts)
            assertEquals(listOf("Live", "Second"), CommentaryStore(database, contest).list().map { it.content.message })
        }
    }

    @Test
    fun fixedHeadSurvivesAppendsButChangedInputsAndReplacementAreRejected() = runBlocking {
        val events = normalize(referenceSource(directory).replay())
        TestDatabase().open().use { database ->
            val generations = GenerationStore(database, contest)
            val active = database.activate(contest, generations.stage(events))
            val jobs = RecomputationStore(database, contest)
            val job = jobs.register(request)
            jobs.register(request.copy(jobId = "obsolete"))
            val earlier = events.single { (it.data as? Run)?.id == "101" }
            generations.append(active, listOf(earlier.copy(data = (earlier.data as Run).copy(isHidden = true))))
            assertEquals(job, jobs.register(request))
            jobs.stage("job", batch)
            val report = jobs.finish("job", finish)
            assertEquals(listOf(first.target()), report.conflicts)
            assertEquals("Second", CommentaryStore(database, contest).list().single().content.message)
            GenerationStore(database, contest, rebuild = true).stage(events)
            assertFailsWith<ObsoleteGeneration> { jobs.finish("obsolete", RecomputeFinish(5, emptyList())) }
            assertFailsWith<ObsoleteGeneration> { jobs.stage("obsolete", batch) }
            assertEquals(report, jobs.finish("job", finish))
        }
    }
}
