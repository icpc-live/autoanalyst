package org.icpclive.autoanalyst.api

import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.icpclive.autoanalyst.model.v1.AnalysisCandidate
import org.icpclive.autoanalyst.model.v1.AnalysisHistoryRequest
import org.icpclive.autoanalyst.model.v1.AnalysisOutcome
import org.icpclive.autoanalyst.model.v1.AnalysisWrite
import org.icpclive.autoanalyst.model.v1.AnalystNote
import org.icpclive.autoanalyst.model.v1.GenerationState
import org.icpclive.autoanalyst.model.v1.NoteWrite
import org.icpclive.autoanalyst.model.v1.RecomputeBatch
import org.icpclive.autoanalyst.model.v1.RecomputeFinish
import org.icpclive.autoanalyst.model.v1.RecomputeRequest
import org.icpclive.autoanalyst.model.v1.RuleAssignment
import org.icpclive.autoanalyst.model.v1.WorkerRegistration
import org.icpclive.autoanalyst.model.v1.target
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import java.sql.SQLException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

@Tag("integration")
class RecoveryTest {
    @TempDir
    lateinit var directory: Path

    private val contest = "practice"
    private val rule = RuleAssignment("RejectedSubmissions", "v1", "a".repeat(64))
    private fun TestDatabase.open() = Database.open(DatabaseConfig(name, "postgres", directory.resolve("unused"), port = port), Secret("test"))

    // Execute the operator files unchanged. Closing an interrupted connection
    // rolls back both the generation state change and its first batch.
    private fun TestDatabase.repair(file: String, target: String, interrupt: Boolean = false) {
        val sql = requireNotNull(javaClass.getResource("/recovery/$file.sql")).readText()
        source.connection.use { connection ->
            connection.autoCommit = false
            connection.createStatement().use {
                it.execute("CREATE TEMP TABLE incident ON COMMIT DROP AS $target")
                it.execute(sql)
            }
            if (!interrupt) connection.commit()
        }
    }

    private fun TestDatabase.number(sql: String) = source.connection.use { c ->
        c.createStatement().use { s ->
            s.executeQuery(sql).use { r ->
                check(r.next())
                r.getLong(1)
            }
        }
    }

    private suspend fun DurableFeed.firstPage(after: Long = 0): String {
        val boundary = checkNotNull(head())
        return flow { stream(after, boundary) { emit(it) } }.first()
    }

    @Test
    fun isolateRunawayRuleResumeAfterInterruptionAndReplayBothFeeds() = runBlocking {
        val db = TestDatabase()
        val events = referenceSource(directory).replay()
        val note = NoteWrite("operator", "Ada", AnalystNote("Watch #t2 on #pA", 440000, listOf("102")))
        val saved = db.open().use { database ->
            val initial = GenerationStore(database, contest)
            val active = database.activate(contest, initial.stage(events))
            val human = CommentaryStore(database, contest).write(null, note)
            val bad = GenerationStore(database, contest, rebuild = true).stage(events)
            val owner = WorkerRegistration("heavy", "incident", false, listOf(rule))
            val session = WorkerStore(database, contest, emptyList()).register(owner).sessionId
            val outcome = AnalysisOutcome(2, rule, "seed", listOf(1, 2), emptyList(), 5, "b".repeat(64))
            AnalysisStore(database, contest).submit(bad.id, AnalysisWrite("heavy", session, outcome))
            // Bulk-generate disposable receipts with separate subjects to simulate runaway output.
            db.execute(
                """
                INSERT INTO analysis_result(contest_id,generation_id,sequence,rule_id,rule_version,config_hash,subject,session_id,outcome)
                SELECT contest_id,generation_id,sequence,rule_id,rule_version,config_hash,'bad-'||i,session_id,
                       outcome || jsonb_build_object('subject','bad-'||i)
                FROM analysis_result CROSS JOIN generate_series(1,1999) i WHERE subject='seed'
                """.trimIndent(),
            )
            WorkerStore(database, contest, emptyList()).release("heavy", session)
            val external = ExternalCommentary(database, contest).firstPage()
            val internal = AnalysisFeed(database, contest).firstPage()
            Triple(human, external, internal) to Triple(active.id, bad.id, session)
        }
        val (human, external, internal) = saved.first
        val (keep, bad, session) = saved.second
        val start = db.number("SELECT min(written_order) FROM analysis_result")
        fun trim(state: String, offset: Long, count: Int = 1000, fallback: Long = keep, id: String = contest, target: Long = bad, interrupt: Boolean = false) {
            db.repair(
                "trim-rule",
                """
                SELECT '$id'::text contest, $fallback keep_id, $target bad_id, '$state'::text expected_state,
                       '${rule.ruleId}'::text bad_rule, 'v1'::text bad_version, '${rule.configHash}'::text bad_hash,
                       '$session'::text bad_session, ${start + offset} first_write, ${start + offset + 999} last_write, $count expected_rows
                """.trimIndent(),
                interrupt,
            )
        }
        assertFailsWith<SQLException> { trim("staged", 0, id = "wrong") }
        assertFailsWith<SQLException> { trim("staged", 0, fallback = -1) }
        assertFailsWith<SQLException> { trim("active", 0, target = keep) }
        assertFailsWith<SQLException> { trim("staged", 0, count = 999) }
        trim("staged", 0, interrupt = true)
        assertEquals(2000L, db.number("SELECT count(*) FROM analysis_result"))
        trim("staged", 0)
        assertEquals(1000L, db.number("SELECT count(*) FROM analysis_result"))
        db.open().use { database ->
            val store = GenerationStore(database, contest)
            assertEquals(GenerationState.ABORTED, store.generation(bad)?.state)
            val workers = WorkerStore(database, contest, emptyList())
            val fresh = workers.register(WorkerRegistration("heavy", "restart", false, listOf(rule))).sessionId
            assertTrue(AnalysisStore(database, contest).history(keep, "heavy", AnalysisHistoryRequest(fresh, rule)).reusable.isEmpty())
            workers.release("heavy", fresh)
        }
        trim("aborted", 1000)
        assertEquals(0L, db.number("SELECT count(*) FROM analysis_result"))
        db.open().use { database ->
            val generation = GenerationStore(database, contest).stage(events)
            assertEquals(keep, generation.id)
            assertEquals(human, CommentaryStore(database, contest).write(null, note))
            val broadcast = ExternalCommentary(database, contest)
            assertEquals(external, broadcast.firstPage())
            val token = Json.parseToJsonElement(external.trim()).jsonObject.getValue("token").jsonPrimitive.content
            val cursor = assertNotNull(broadcast.position(token))
            val feed = AnalysisFeed(database, contest)
            val resumed = feed.firstPage(internal.lines().count { it.isNotBlank() }.toLong())
            assertEquals(2, resumed.lines().count { "\"workers\"" in it })
            assertEquals(internal + resumed, feed.firstPage())
            val after = assertNotNull(feed.head())
            database.activate(contest, GenerationStore(database, contest, rebuild = true).stage(events))
            CommentaryStore(database, contest).write(null, note.copy(requestId = "later"))
            assertEquals(cursor + 1, broadcast.head())
            assertTrue("Watch" in broadcast.firstPage(cursor))
            assertTrue(feed.firstPage(after).isNotBlank())
            assertEquals(human.enteredFeedAt, CommentaryStore(database, contest).list().single { it.id == human.id }.enteredFeedAt)
        }
    }

    @Test
    fun correctDeliveredClaimBeforeTrimmingRetiredRuleWithoutChangingTheJournals() = runBlocking {
        val db = TestDatabase()
        val events = referenceSource(directory).replay()
        val outcome = AnalysisOutcome(
            2,
            rule,
            "submission:101",
            listOf(1, 2),
            listOf(AnalysisCandidate("submission:101", 180000, "Incorrect claim", listOf("1"), listOf("bridges"), listOf("101"))),
            5,
        )
        val incident = db.open().use { database ->
            val bad = database.activate(contest, GenerationStore(database, contest).stage(events))
            val workers = WorkerStore(database, contest, emptyList())
            val session = workers.register(WorkerRegistration("heavy", "owner", false, listOf(rule))).sessionId
            AnalysisStore(database, contest).submit(bad.id, AnalysisWrite("heavy", session, outcome))
            workers.release("heavy", session)
            val store = CommentaryStore(database, contest)
            val original = store.list().single()
            val jobs = RecomputationStore(database, contest)
            val fixed = outcome.copy(rule = rule.copy(version = "v2"), candidates = emptyList())
            for (dry in listOf(true, false)) {
                val id = if (dry) "preview" else "correct"
                jobs.register(RecomputeRequest(id, listOf(fixed.rule), dryRun = dry))
                jobs.stage(id, RecomputeBatch(listOf(fixed)))
                val report = jobs.finish(id, RecomputeFinish(5, listOf(fixed.target())))
                assertTrue(report.changes.single().proposed.retracted)
                assertEquals(!dry, store.get(original.id).content.retracted)
            }
            val replacement = database.activate(contest, GenerationStore(database, contest, rebuild = true).stage(events))
            val order = db.number("SELECT written_order FROM analysis_result")
            val target = """
                SELECT 'practice'::text contest, ${replacement.id} keep_id, ${bad.id} bad_id, 'retired'::text expected_state,
                       '${rule.ruleId}'::text bad_rule, 'v1'::text bad_version, '${rule.configHash}'::text bad_hash,
                       '$session'::text bad_session, $order first_write, $order last_write, 1 expected_rows
            """.trimIndent()
            Triple(target, AnalysisFeed(database, contest).firstPage(), ExternalCommentary(database, contest).firstPage())
        }
        db.repair("trim-rule", incident.first)
        db.open().use { database ->
            assertEquals(incident.second, AnalysisFeed(database, contest).firstPage())
            val broadcast = ExternalCommentary(database, contest).firstPage()
            assertEquals(incident.third, broadcast)
            val messages = broadcast.trim().lines().map { Json.parseToJsonElement(it).jsonObject }
            assertEquals(2, messages.size)
            assertEquals(1, messages.map { it["id"] }.distinct().size)
            assertEquals(2, messages.map { it["token"] }.distinct().size)
        }
    }

    @Test
    fun discardOnlyPrivateJobOutputAndKeepTheRegistration() = runBlocking {
        val db = TestDatabase()
        val request = RecomputeRequest("incident", listOf(rule))
        val generation = db.open().use { database ->
            val active = database.activate(contest, GenerationStore(database, contest).stage(referenceSource(directory).replay()))
            val jobs = RecomputationStore(database, contest)
            jobs.register(request)
            jobs.stage(request.jobId, RecomputeBatch(listOf(AnalysisOutcome(2, rule, "submission:101", listOf(1, 2), emptyList(), 5))))
            active.id
        }
        val started = db.number("SELECT started_order FROM recomputation_job")
        val target = """
            SELECT 'practice'::text contest, $generation generation, 'incident'::text bad_job, $started started,
                   'RejectedSubmissions'::text bad_rule, 'submission:101'::text first_subject,
                   'submission:101'::text last_subject, 1 expected_rows
        """.trimIndent()
        assertFailsWith<SQLException> { db.repair("discard-job", target.replace("1 expected_rows", "2 expected_rows")) }
        db.repair("discard-job", target)
        assertEquals(0L, db.number("SELECT count(*) FROM recomputation_result"))
        assertEquals(1L, db.number("SELECT count(*) FROM recomputation_job"))
    }
}
