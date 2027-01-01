package org.icpclive.autoanalyst.api

import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.takeWhile
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.encodeToJsonElement
import org.icpclive.autoanalyst.client.ApiException
import org.icpclive.autoanalyst.client.AutoAnalystClient
import org.icpclive.autoanalyst.model.ContestStatus
import org.icpclive.autoanalyst.model.v1.AnalysisFrame
import org.icpclive.autoanalyst.model.v1.AnalystNote
import org.icpclive.autoanalyst.model.v1.CheckpointWrite
import org.icpclive.autoanalyst.model.v1.Commentary
import org.icpclive.autoanalyst.model.v1.EditBatch
import org.icpclive.autoanalyst.model.v1.Generation
import org.icpclive.autoanalyst.model.v1.GenerationState
import org.icpclive.autoanalyst.model.v1.MappingAction
import org.icpclive.autoanalyst.model.v1.MappingWrite
import org.icpclive.autoanalyst.model.v1.NoteWrite
import org.icpclive.autoanalyst.model.v1.RecomputeReport
import org.icpclive.autoanalyst.model.v1.Result
import org.icpclive.autoanalyst.model.v1.Run
import org.icpclive.autoanalyst.model.v1.ScoreboardWrite
import org.icpclive.autoanalyst.model.v1.SequenceRange
import org.icpclive.autoanalyst.model.v1.SourceStatus
import org.icpclive.autoanalyst.model.v1.SubmissionFiles
import org.icpclive.autoanalyst.model.v1.WorkerFrame
import org.icpclive.autoanalyst.model.v1.WorkerHeartbeat
import org.icpclive.autoanalyst.model.v1.WorkerRegistration
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.io.TempDir
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.nio.file.Path
import java.util.concurrent.TimeUnit
import kotlin.io.path.appendText
import kotlin.io.path.createDirectories
import kotlin.io.path.readText
import kotlin.io.path.writeText
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

@Tag("integration")
class ApiProcessTest {
    @TempDir
    lateinit var directory: Path

    private val output get() = directory.resolve("output")
    private val logs get() = output.readText()
    private val api get() = directory.resolve("api.yaml")

    private fun reserve(port: Int = 0) = ServerSocket().apply {
        bind(InetSocketAddress("127.0.0.1", port))
    }

    private fun ports() = reserve().use { first ->
        reserve().use { second -> first.localPort to second.localPort }
    }

    @Test
    fun packagedServerIsolatesListenersAndHandlesSigterm() {
        val (internal, external) = ports()
        val db = TestDatabase(empty = true)
        configure(internal, external, db)
        val site = directory.resolve("site").createDirectories()
        site.resolve("index.html").writeText("iCAT")
        site.resolve("assets").createDirectories().resolve("app.js").writeText("app()")
        api.appendText("\nicatDirectory: site")
        runApi("serve") { process ->
            awaitStartup(process)
            for (path in listOf("/icat/contests/practice/", "/icat/contests/practice/status", "/icat/assets/app.js")) {
                assertEquals(200, status(internal, path))
                assertEquals(404, status(external, path))
            }
            for (path in listOf("/icat/contests/practice/app.js", "/icat/assets/missing.js", "/api/v1/missing", "/icat/api/teams")) {
                assertEquals(404, status(internal, path))
            }
            assertEquals(200, status(internal, "/health/live"))
            assertEquals(200, status(internal, "/health/ready"))
            for (path in listOf("/health/live", "/health/ready", "/api/v1/contests/practice/state", "/swagger")) {
                assertEquals(404, status(external, path, hostPort = internal))
            }
            process.destroy()
            assertTrue(process.waitFor(10, TimeUnit.SECONDS))
            assertEquals(2, logs.lines().count { "listener_stopped" in it }, logs)
        }
        db.execute("INSERT INTO contest(id) VALUES ('retained')")
        runApi("serve") { process ->
            awaitStartup(process)
            db.source.connection.use { connection ->
                connection.createStatement().use { statement ->
                    statement.executeQuery("SELECT id FROM contest").use {
                        assertTrue(it.next())
                        assertEquals("retained", it.getString(1))
                    }
                }
            }
            process.destroy()
            assertTrue(process.waitFor(10, TimeUnit.SECONDS))
        }
    }

    @Test
    @Tag("spec")
    fun exportOpenApi() {
        val (internal, external) = ports()
        configure(internal, external)
        runApi("serve") { process ->
            awaitStartup(process)
            val url = java.net.URI("http://127.0.0.1:$internal/api/v1/openapi.json").toURL()
            Path.of(System.getProperty("spec.output")).writeText(url.readText())
        }
    }

    @Test
    fun internalContractMatchesThePackagedApi() {
        val (internal, external) = ports()
        configure(internal, external)
        runApi("serve") { process ->
            awaitStartup(process)
            verifyContract("http://127.0.0.1:$internal")
            for (path in listOf(
                "/api/v1/contests/practice/status",
                "/api/v1/contests/practice/workers",
                "/api/v1/openapi.json",
                "/swagger",
                "/swagger/swagger-ui.css",
                "/swagger/swagger-ui-bundle.js",
            )) {
                assertEquals(200, status(internal, path), path)
                assertEquals(404, status(external, path, hostPort = internal), path)
            }
            process.destroy()
            assertTrue(process.waitFor(10, TimeUnit.SECONDS))
        }
    }

    @Test
    fun temporaryDatabaseOutageAffectsOnlyReadiness() {
        val (internal, external) = ports()
        val db = TestDatabase()
        configure(internal, external, db)
        runApi("serve") { process ->
            awaitStartup(process)
            assertEquals(200, status(internal, "/health/ready"))
            db.withConnectionsDisabled {
                assertEquals(503, status(internal, "/health/ready"))
                assertEquals(200, status(internal, "/health/live"))
                AutoAnalystClient("http://127.0.0.1:$internal").use { client ->
                    assertEquals(ContestStatus("practice", false), runBlocking { client.contestStatus("practice") })
                }
            }
            // The pool may still be replacing connections that died during the outage.
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10)
            while (status(internal, "/health/ready") == 503 && System.nanoTime() < deadline) Thread.sleep(100)
            assertEquals(200, status(internal, "/health/ready"), logs)
            process.destroy()
            assertTrue(process.waitFor(10, TimeUnit.SECONDS))
        }
    }

    @Test
    fun corruptHistoryFailsBeforeServingAndOfflineValidationStillWorks() {
        val (internal, external) = ports()
        val db = TestDatabase()
        configure(internal, external, db)
        db.execute("UPDATE flyway_schema_history SET checksum = 42")
        runApi("validate-config") { process ->
            assertTrue(process.waitFor(10, TimeUnit.SECONDS))
            assertEquals(0, process.exitValue(), logs)
            assertFalse("database_ready" in logs)
        }
        runApi("serve") { process ->
            assertTrue(process.waitFor(15, TimeUnit.SECONDS))
            assertEquals(3, process.exitValue(), logs)
            assertContains(logs, "migration_failed")
            assertContains(logs, "FlywayValidateException")
            assertFalse("api_started" in logs)
            assertFalse("listener_stopped" in logs)
        }
    }

    private fun awaitStartup(process: Process) {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(15)
        while (process.isAlive && "api_started" !in logs && System.nanoTime() < deadline) Thread.sleep(50)
        assertContains(logs, "database_ready")
        assertContains(logs, "api_started")
    }

    @Test
    fun validationIsOfflineAndBindFailureClosesTheFirstListener() {
        reserve().use { occupied ->
            val internal = reserve().use { it.localPort }
            configure(internal, occupied.localPort)
            runApi("validate-config") { process ->
                assertTrue(process.waitFor(10, TimeUnit.SECONDS))
                assertEquals(0, process.exitValue(), logs)
                assertContains(logs, "configuration_valid")
                assertFalse("api_started" in logs)
            }
            runApi("serve") { process ->
                assertTrue(process.waitFor(15, TimeUnit.SECONDS), "API did not exit after bind failure. $logs")
                assertEquals(1, process.exitValue(), logs)
                assertContains(logs, "listener_failed")
                assertContains(logs, "listener_stopped")
                assertFalse("api_started" in logs)
            }
            reserve(internal).close()
        }
    }

    @Test
    fun bothCommandsRejectInvalidConfigWithoutEchoingInputs() {
        configure(8100, 8099)
        api.writeText("internal: {port: SENSITIVE_VALUE}")
        for (command in listOf("serve", "validate-config")) {
            runApi(command) { process ->
                assertTrue(process.waitFor(10, TimeUnit.SECONDS))
                assertEquals(2, process.exitValue(), logs)
                assertContains(logs, "api.yaml")
                assertContains(logs, "internal.port")
            }
        }
    }

    private fun startWorker(root: Path, worker: String, logName: String, vararg options: String): Process {
        val executable = Path.of(System.getProperty("katalyzer.home"), "bin", "katalyzer")
        val builder = ProcessBuilder(executable.toString(), "serve", "--config", root.toString(), "--worker", worker, *options)
        builder.environment()["JAVA_HOME"] = System.getProperty("java.home")
        return builder.directory(root.toFile()).redirectErrorStream(true).redirectOutput(directory.resolve(logName).toFile()).start()
    }

    private suspend fun withMain(block: suspend () -> Unit) = withWorker("main", block)

    private suspend fun withSources(block: suspend () -> Unit) = withWorker("sources", block)

    private suspend fun withWorker(id: String, block: suspend () -> Unit) {
        directory.resolve("workers").createDirectories().resolve("$id.yaml").writeText(requireNotNull(javaClass.getResource("/$id.yaml")).readText())
        val worker = startWorker(directory, id, "$id.log")
        try {
            block()
        } catch (failure: Throwable) {
            throw AssertionError(directory.resolve("$id.log").readText(), failure)
        } finally {
            worker.destroy()
            if (!worker.waitFor(5, TimeUnit.SECONDS)) worker.destroyForcibly().waitFor()
        }
    }

    @Test
    fun independentWorkersReplayAndFenceAReplacedProcess() {
        val (internal, external) = ports()
        val db = TestDatabase()
        configure(internal, external, db)
        referenceSource(directory)
        api.appendText("\nrequiredWorkers: [main]\ningestion: {settingsFile: settings.json}")
        val root = directory.resolve("worker-only")
        val files = root.resolve("workers").createDirectories()
        root.resolve("common.yaml").writeText(directory.resolve("common.yaml").readText())
        files.resolve("main.yaml").writeText("scoreboard: true\nrules: [{type: ProblemFirstSolved, version: v1}, {type: RankPredictor, version: v1}]")
        files.resolve("extra.yaml").writeText("scoreboard: false\nrules: [{type: RankingChange, version: v1}]")
        val workers = mutableListOf<Process>()
        fun start(worker: String, logName: String, vararg options: String) = startWorker(root, worker, logName, *options).also { workers.add(it) }
        runApi("serve") { process ->
            awaitStartup(process)
            AutoAnalystClient("http://127.0.0.1:$internal").use { client ->
                runBlocking {
                    val generation = client.generations("practice").single()
                    suspend fun sessions() = client.workers("practice").sessions.associateBy { it.workerId }
                    suspend fun caughtUp(exclude: String? = null) = sessions().let { map ->
                        map["main"]?.sessionId != exclude &&
                            map.keys == setOf("main", "extra") && map.values.all {
                                it.generationId == generation.id && it.receivedThrough == generation.throughSequence && it.progress?.lag == 0L
                            }
                    }
                    try {
                        assertEquals(listOf("main"), client.workers("practice").requiredWorkers)
                        suspend fun board() = client.scoreboard("practice", generation.id)
                        assertNull(board())
                        assertEquals(404, status(external, "/api/v1/contests/practice/generations/1/scoreboard"))
                        assertEquals(503, status(internal, "/health/ready"))
                        assertEquals(503, status(internal, "/api/v1/contests/practice/scoreboard"))
                        assertEquals(503, status(internal, "/api/v1/contests/practice/commentary"))
                        assertEquals(404, status(external, "/api/v1/contests/practice/commentary"))
                        assertEquals(404, status(external, "/api/v1/contests/practice/scoreboard"))
                        val first = start("main", "first")
                        awaitCondition { status(internal, "/health/ready") == 200 }
                        verifyActiveContract(client)
                        val firstSolve = client.commentary("practice").single()
                        assertEquals("submission:102", firstSolve.logicalKey)
                        assertEquals("ProblemFirstSolved", firstSolve.ruleId)
                        assertEquals("#t2 is the first team to solve problem #pA", firstSolve.content.analystMessage)
                        val extra = start("extra", "extra")
                        awaitCondition { caughtUp() }
                        awaitCondition { board() != null }
                        val snapshot = checkNotNull(board())
                        val operations = requireNotNull(client.contestStatus("practice").operations)
                        assertEquals(fixture("operations"), Json.encodeToJsonElement(operations))
                        assertEquals(snapshot.revision, operations.scoreboardRevision)
                        verifyScoreboardContract(snapshot)
                        awaitCondition { sessions().getValue("main").progress?.committedThrough == snapshot.throughSequence }
                        val original = sessions()
                        val old = original.getValue("main")
                        assertTrue(old.scoreboard)
                        assertEquals(0, old.progress?.lag)
                        verifyRuleResults(db, old.sessionId)
                        verifyCommentaryContract(client)
                        assertEquals("RankingChange", original.getValue("extra").rules.single().ruleId)
                        val write = ScoreboardWrite("main", old.sessionId, snapshot)
                        assertEquals(1, client.submitScoreboard("practice", write).revision)
                        val unauthorized = write.copy(workerId = "extra", sessionId = original.getValue("extra").sessionId)
                        assertEquals(409, assertFailsWith<ApiException> { client.submitScoreboard("practice", unauthorized) }.status)
                        val changed = write.copy(snapshot = snapshot.copy(contestTimeMs = 0))
                        assertEquals(409, assertFailsWith<ApiException> { client.submitScoreboard("practice", changed) }.status)
                        val next = start("main", "next", "--replace-session", old.sessionId)
                        awaitCondition { caughtUp(old.sessionId) }
                        awaitCondition { board()?.revision == 2L }
                        val replacement = checkNotNull(board())
                        assertEquals(listOf(firstSolve), client.commentaryHistory("practice", firstSolve.id))
                        verifyRuleResults(db, old.sessionId)
                        assertEquals(old.progress, sessions().getValue("main").progress)
                        assertEquals(snapshot.rows, replacement.rows)
                        assertEquals(409, assertFailsWith<ApiException> { client.submitScoreboard("practice", write) }.status)
                        assertTrue(first.waitFor(6, TimeUnit.SECONDS))
                        assertEquals(1, first.exitValue())
                        assertContains(directory.resolve("first").readText(), "worker_conflict")
                        val stale = assertFailsWith<ApiException> { client.heartbeat("practice", "main", WorkerHeartbeat(old.sessionId)) }
                        assertEquals(409, stale.status)
                        awaitCondition { sessions().getValue("extra").lastHeartbeatAt > original.getValue("extra").lastHeartbeatAt }
                        val remaining = sessions().getValue("extra")
                        assertEquals(original.getValue("extra").sessionId, remaining.sessionId)
                        for (logName in listOf("first", "extra", "next")) {
                            val text = directory.resolve(logName).readText()
                            assertContains(text, "\"after\":0")
                            assertContains(text, "replay_complete")
                            assertContains(text, "\"submissions\":3")
                        }
                        next.destroy()
                        extra.destroy()
                        awaitCondition { sessions().isEmpty() }
                    } catch (failure: Throwable) {
                        val diagnostics = listOf("first", "extra", "next").map { runCatching { directory.resolve(it).readText() }.getOrNull() }
                        throw AssertionError(diagnostics.joinToString("\n"), failure)
                    } finally {
                        workers.filter { it.isAlive }.forEach { it.destroyForcibly().waitFor() }
                    }
                }
            }
            process.destroy()
            assertTrue(process.waitFor(10, TimeUnit.SECONDS))
        }
    }

    @Test
    fun historicalReplayPreservesPredictionsPublishesMissedSolvesAndCorrectsOnce() {
        val (internal, external) = ports()
        val db = TestDatabase()
        configure(internal, external, db)
        referenceSource(directory)
        api.appendText("\nrequiredWorkers: [main]\ningestion: {settingsFile: settings.json}\nsources: {enabled: true}")
        val file = directory.resolve("contest.ndjson")
        val raw = file.readText().trim().lines()
        val lines = raw.toMutableList()
        lines[10] = raw[10].attach("101")
        lines[14] = raw[14].attach("103")
        archive("101", "a\nb\nc")
        archive("103", "a\nB\nc")
        val broadcast = BroadcastChecks(external, directory)
        data class Replay(val messages: List<Commentary>, val published: Map<Long, List<String>>, val generationId: Long)
        fun snapshot() = db.source.connection.use { connection ->
            connection.createStatement().use { statement ->
                fun rows(sql: String) = statement.executeQuery(sql).use { results ->
                    buildList { while (results.next()) add(results.getString(1)) }
                }
                listOf(
                    rows("SELECT snapshot->'rows' FROM scoreboard s JOIN generation g ON g.id = s.generation_id WHERE g.state = 'active'"),
                    rows("SELECT outcome FROM analysis_result r JOIN generation g ON g.id = r.generation_id WHERE g.state = 'active' ORDER BY sequence, rule_id, subject"),
                    rows("SELECT to_jsonb(r) FROM commentary_revision r ORDER BY commentary_id, revision"),
                )
            }
        }
        fun reconstruct(input: List<String>, missing: String? = null, resume: Long? = null): Replay {
            file.writeText(input.joinToString("\n", postfix = "\n"))
            lateinit var replay: Replay
            val attempts = List(2) { attempt ->
                val args = if (attempt == 0) emptyArray() else arrayOf("--rebuild-contest")
                runApi("serve", *args) { process ->
                    awaitStartup(process)
                    AutoAnalystClient("http://127.0.0.1:$internal").use { client ->
                        runBlocking {
                            // A resumed generation can already have zero lag at registration.
                            // Wait for this process to report receiving the replay as well.
                            suspend fun replayProgress(id: String) = client.workers("practice").sessions.singleOrNull { it.workerId == id }?.let { worker ->
                                worker.progress?.takeIf { worker.generationId == it.generationId && worker.receivedThrough == it.headSequence }
                            }

                            // Settle optional work before activation so the two passes
                            // compare the same coverage, including any deferred subject.
                            withSources {
                                awaitCondition {
                                    val progress = replayProgress("sources") ?: return@awaitCondition false
                                    if (missing == null) return@awaitCondition progress.lag == 0L
                                    val gap = progress.incomplete.singleOrNull() ?: return@awaitCondition false
                                    gap.fromSequence == gap.throughSequence && progress.committedThrough > 0
                                }
                                withMain {
                                    awaitCondition {
                                        replayProgress("main")?.lag == 0L && status(internal, "/health/ready") == 200
                                    }
                                }
                                if (missing != null) assertEquals(SourceStatus.UNAVAILABLE, client.submissionFiles("practice", missing).status)
                                val active = client.contestState("practice").generation
                                if (attempt == 0 && resume != null) assertEquals(resume, active.id)
                                if (attempt == 1) assertTrue(active.id > replay.generationId)
                                replay = Replay(client.commentary("practice", includeRetracted = true), broadcast.replayedMessages(), active.id)
                            }
                            val remaining = client.workers("practice").sessions
                            check(remaining.isEmpty()) {
                                remaining.joinToString("\n") {
                                    val log = directory.resolve("${it.workerId}.log")
                                    "Session ${it.sessionId} still owned by ${it.workerId}: ${log.readText()}"
                                }
                            }
                        }
                    }
                    process.destroy()
                    assertTrue(process.waitFor(10, TimeUnit.SECONDS))
                }
                snapshot() to replay.published
            }
            assertEquals(attempts.first(), attempts.last())
            return replay
        }
        val initial = reconstruct(lines.take(11)).messages
        assertEquals("Contest has started", initial.single { it.ruleId == "ContestStatusTransitions" && it.logicalKey == "contest:start" }.content.message)
        val original = initial.single { it.ruleId == "RankPredictor" }
        assertEquals("RankPredictor", original.ruleId)
        assertFalse(original.unverified)
        // The later solve arrives first. The original pending state of 101
        // disappears in preload and a duplicate 102 event is redelivered.
        val reordered = lines.take(12) + lines.slice(14..15) + lines.slice(12..13) + lines[13] + lines.last()
        val (recovered, recoveredFeed) = reconstruct(reordered)
        assertEquals(
            setOf(
                "ContestStatusTransitions",
                "ProblemFirstSolved",
                "RankingChange",
                "RankPredictor",
                "AllProblemsSolved",
                "AllTeamsSolvedOneProblem",
                "RejectedSubmissions",
                "SmallFixAfterAccepted",
            ),
            recovered.map { it.ruleId }.toSet(),
        )
        val fix = recovered.single { it.ruleId == "SmallFixAfterAccepted" }
        assertEquals("submission:103", fix.logicalKey)
        assertFalse(fix.unverified)
        assertTrue(fix.enteredFeedAt != null)
        assertEquals(listOf(fix.content.message), recoveredFeed[fix.id])
        val prediction = recovered.single { it.id == original.id }
        assertTrue(prediction.unverified)
        assertEquals(original.content, prediction.content)
        assertEquals(original.enteredFeedAt, prediction.enteredFeedAt)
        val solve = recovered.single { it.ruleId == "ProblemFirstSolved" }
        assertEquals("submission:102", solve.logicalKey)
        assertEquals(1, solve.revision)
        val teams = recovered.single { it.ruleId == "AllTeamsSolvedOneProblem" }
        val problems = recovered.single { it.ruleId == "AllProblemsSolved" }
        assertEquals(listOf("103"), teams.content.submissionIds)
        assertEquals(listOf("102"), problems.content.submissionIds)
        val changed = lines.toMutableList()
        changed[13] = changed[13].replace("\"AC\"", "\"WA\"")
        // A late WA at minute ten replaces 101 as the predecessor of 103.
        // The previous comparison cannot confirm this pair without 104's ZIP.
        changed[16] = raw[10].replace("101", "104").replace("0:03:", "0:10:").replace("\"11\"", "\"17\"")
        changed += raw[11].replace("101", "104").replace("201", "204").replace("0:03:", "0:10:").replace("\"12\"", "\"18\"")
        changed += raw.last().replace("\"17\"", "\"19\"")
        val (corrected, pendingFeed, generation) = reconstruct(changed, missing = "104")
        val uncertain = corrected.single { it.id == fix.id }
        assertTrue(uncertain.unverified)
        assertEquals(fix.content, uncertain.content)
        assertEquals(fix.enteredFeedAt, uncertain.enteredFeedAt)
        assertEquals(recoveredFeed[fix.id], pendingFeed[fix.id])
        val withdrawn = corrected.single { it.id == solve.id }
        assertTrue(withdrawn.content.retracted)
        assertEquals(solve.enteredFeedAt, withdrawn.enteredFeedAt)
        assertEquals(2, withdrawn.revision)
        assertEquals("submission:103", corrected.single { it.ruleId == "ProblemFirstSolved" && !it.content.retracted }.logicalKey)
        assertEquals(prediction, corrected.single { it.id == original.id })
        assertTrue(corrected.single { it.id == teams.id }.content.retracted)
        assertEquals(listOf("103"), corrected.single { it.id == problems.id }.content.submissionIds)
        val rejection = corrected.single { it.ruleId == "RejectedSubmissions" && it.logicalKey == "submission:102" }
        assertEquals("{team:2} fails its first attempt on {problem:bridges} due to WA", rejection.content.message)
        // Only the source reference changes. An ordinary restart can close
        // the gap on the active generation before the forced rebuild.
        changed[16] = changed[16].attach("104")
        archive("104", "X\nY\nZ")
        val (compared, comparedFeed) = reconstruct(changed, resume = generation)
        val removed = compared.single { it.id == fix.id }
        assertFalse(removed.unverified)
        assertTrue(removed.content.retracted)
        assertEquals(fix.enteredFeedAt, removed.enteredFeedAt)
        assertEquals(corrected.filterNot { it.id == fix.id }, compared.filterNot { it.id == fix.id })
        val correction = "Correction. This commentary has been withdrawn."
        assertEquals(listOf(fix.content.message, correction), comparedFeed[fix.id])
        val (restored, restoredFeed) = reconstruct(lines)
        val reinstated = restored.single { it.id == fix.id }
        assertEquals(fix.content, reinstated.content)
        assertEquals(fix.enteredFeedAt, reinstated.enteredFeedAt)
        assertEquals(4, reinstated.revision)
        assertFalse(reinstated.unverified)
        assertEquals(listOf(fix.content.message, correction, fix.content.message), restoredFeed[fix.id])
        val milestone = restored.single { it.id == teams.id }
        assertEquals(teams.content, milestone.content)
        assertEquals(teams.enteredFeedAt, milestone.enteredFeedAt)
        assertEquals(3, milestone.revision)
        assertTrue(restored.single { it.id == rejection.id }.content.retracted)
    }

    @Test
    fun workerFollowsReplacementThroughApiCrashesOnBothSidesOfCommit() = runBlocking {
        val (internal, external) = ports()
        val db = TestDatabase()
        configure(internal, external, db)
        referenceSource(directory)
        api.appendText("\nrequiredWorkers: [main]\ningestion: {settingsFile: settings.json}")
        fun activeId() = db.source.connection.use { connection ->
            connection.createStatement().use { statement ->
                statement.executeQuery("SELECT id FROM generation WHERE state = 'active'").use { if (it.next()) it.getLong(1) else null }
            }
        }
        fun crash(process: Process) {
            process.destroyForcibly()
            assertTrue(process.waitFor(10, TimeUnit.SECONDS))
        }
        withMain {
            runApi("serve") { process ->
                awaitStartup(process)
                runBlocking { awaitCondition { activeId() == 1L } }
                crash(process)
            }
            // Hold the transaction after writing its new activation frame. The
            // server cannot reach COMMIT before the test kills the process.
            db.execute(
                """
                CREATE FUNCTION pause_activation() RETURNS trigger LANGUAGE plpgsql AS '
                BEGIN PERFORM pg_advisory_xact_lock(4221); RETURN NEW; END';
                CREATE TRIGGER pause_activation AFTER INSERT ON analysis_event
                    FOR EACH ROW WHEN (NEW.payload->>'type' = 'generation-activated')
                    EXECUTE FUNCTION pause_activation()
                """.trimIndent(),
            )
            db.source.connection.use { lock ->
                lock.createStatement().use { statement ->
                    statement.execute("SELECT pg_advisory_lock(4221)")
                    runApi("serve", "--rebuild-contest") { process ->
                        awaitStartup(process)
                        runBlocking {
                            awaitCondition {
                                statement.executeQuery("SELECT 1 FROM pg_locks WHERE NOT granted AND locktype = 'advisory' AND objid = 4221").use { it.next() }
                            }
                        }
                        assertEquals(1, activeId())
                        crash(process)
                    }
                }
            }
            db.execute("DROP TRIGGER pause_activation ON analysis_event")
            assertEquals(1, activeId())
            runApi("serve") { process ->
                awaitStartup(process)
                runBlocking { awaitCondition { activeId() == 2L } }
                crash(process)
            }
        }
        runApi("serve") { process ->
            awaitStartup(process)
            assertEquals(2, activeId())
            db.source.connection.use { connection ->
                connection.createStatement().use { statement ->
                    statement.executeQuery("SELECT count(*) FROM analysis_event WHERE payload->>'type' = 'generation-activated'").use {
                        assertTrue(it.next())
                        assertEquals(2, it.getInt(1))
                    }
                    statement.executeQuery("SELECT count(*) FROM commentary_revision WHERE external_sequence IS NOT NULL").use {
                        assertTrue(it.next())
                        assertEquals(REFERENCE_COMMENTARY_COUNT, it.getInt(1))
                    }
                }
            }
            process.destroy()
            assertTrue(process.waitFor(10, TimeUnit.SECONDS))
        }
    }

    @Test
    fun forcedRestartPreservesActiveReadsAndNotesUntilCutover() {
        val (internal, external) = ports()
        val db = TestDatabase()
        configure(internal, external, db)
        referenceSource(directory)
        api.appendText("\nrequiredWorkers: [main]\ningestion: {settingsFile: settings.json, tuningFiles: [tuning.json]}")
        val tuning = directory.resolve("tuning.json")
        tuning.writeText("[]")
        val request = NoteWrite("during-rebuild", "Ada", AnalystNote("Watch #t2 on #pA", 435000))
        AutoAnalystClient("http://127.0.0.1:$internal").use { client ->
            fun launch(vararg args: String, checks: suspend () -> Unit) {
                runApi("serve", *args) { process ->
                    awaitStartup(process)
                    runBlocking { checks() }
                    process.destroy()
                    assertTrue(process.waitFor(10, TimeUnit.SECONDS))
                }
            }
            suspend fun ready() = awaitCondition { status(internal, "/health/ready") == 200 }
            suspend fun state() = client.contestState("practice")
            suspend fun status() = client.contestStatus("practice")
            launch {
                withMain { ready() }
                assertEquals(1, state().generation.id)
            }
            launch {
                ready()
                assertEquals(1, client.generations("practice").size)
                assertEquals(null, status().stagedGeneration)
            }
            launch("--rebuild-contest") {
                val recovery = status()
                assertEquals(1, recovery.activeGenerationId)
                assertEquals(2, recovery.stagedGeneration?.id)
                assertEquals(1, state().generation.id)
                assertEquals(1, client.activeScoreboard("practice").generationId)
                assertEquals(410, assertFailsWith<ApiException> { client.eventFeed("practice", 1).toList() }.status)
                assertEquals(REFERENCE_COMMENTARY_COUNT, client.commentary("practice").size)
                val note = client.createNote("practice", request)
                assertEquals(200, status(external, "/api/contests/contest/commentary/${note.id}"))
            }
            launch {
                assertEquals(2, status().stagedGeneration?.id)
                val before = client.commentary("practice")
                withMain { ready() }
                assertEquals(2, state().generation.id)
                assertEquals(GenerationState.RETIRED, client.generation("practice", 1).state)
                assertEquals(before, client.commentary("practice"))
                assertEquals(before.last(), client.createNote("practice", request))
            }
            tuning.writeText("""[{"type":"overrideContestSettings","name":"Renamed"}]""")
            launch {
                assertEquals(3, status().stagedGeneration?.id)
                assertEquals("Practice Contest", state().contest.name)
                withMain { ready() }
                assertEquals("Renamed", state().contest.name)
            }
            tuning.writeText("""[{"type":"overrideContestSettings","name":"Renamed","freezeTimeSeconds":420}]""")
            launch {
                assertTrue(status().historyRestricted)
                assertEquals(503, status(internal, "/api/v1/contests/practice/submissions"))
                assertEquals(503, status(external, "/api/contests/contest/commentary"))
                assertEquals(503, status(internal, "/api/v1/contests/practice/analysis-feed"))
                withMain { ready() }
                assertTrue(client.submissions("practice").filter { it.contestTimeMs >= 420000 }.all { it.result is Result.Pending })
                assertEquals(503, status(internal, "/api/v1/contests/practice/commentary"))
            }
        }
    }

    @Test
    fun externalCommentaryReplaysAndCorrectsAcrossRestart() {
        val (internal, external) = ports()
        configure(internal, external)
        referenceSource(directory)
        api.appendText("\nrequiredWorkers: [main]\ningestion: {settingsFile: settings.json}")
        val broadcast = BroadcastChecks(external, directory)
        runApi("serve") { process ->
            awaitStartup(process)
            for (path in listOf("/commentary", "/commentary/1", "/event-feed")) {
                assertEquals(503, status(external, "/api/contests/contest$path"))
                assertEquals(404, status(internal, "/api/contests/contest$path", hostPort = external))
                assertEquals(404, status(external, "/api/contests/practice$path"))
            }
            AutoAnalystClient("http://127.0.0.1:$internal").use { client ->
                runBlocking {
                    withMain { awaitCondition { status(internal, "/health/ready") == 200 } }
                    broadcast.verifyLive(client)
                }
            }
            process.destroy()
            assertTrue(process.waitFor(10, TimeUnit.SECONDS))
        }
        runApi("serve") { process ->
            awaitStartup(process)
            runBlocking { awaitCondition { status(internal, "/health/ready") == 200 } }
            broadcast.verifyRestart()
            process.destroy()
            assertTrue(process.waitFor(10, TimeUnit.SECONDS))
        }
    }

    @Test
    @Tag("browser")
    fun packagedAnalystWorkspace() {
        val (internal, external) = ports()
        configure(internal, external)
        referenceSource(directory)
        val frontend = Path.of(System.getProperty("icat.home"))
        api.appendText("\nrequiredWorkers: [main]\ningestion: {settingsFile: settings.json}\nicatDirectory: ${frontend.resolve("build/dist")}")
        runApi("serve") { process ->
            awaitStartup(process)
            runBlocking {
                withMain {
                    awaitCondition { status(internal, "/health/ready") == 200 }
                    browser(frontend, internal, external, "contest")
                }
            }
        }
    }

    @Test
    @Tag("browser")
    fun releaseUpdateAndRollback() {
        val (internal, external) = ports()
        val db = TestDatabase(empty = true)
        val runner = ProcessBuilder(
            "python3",
            "-B",
            "tests/release/rehearse.py",
            directory.toString(),
            internal.toString(),
            external.toString(),
            db.port.toString(),
            db.name,
        ).directory(Path.of(System.getProperty("release.root")).toFile())
        runner.environment()["JAVA_HOME"] = System.getProperty("java.home")
        runScenario(runner, "release")
    }

    private fun browser(frontend: Path, internal: Int, external: Int, scenario: String) {
        val runner = ProcessBuilder("sh", "node.sh", "run", "browser", "--", "$scenario.spec.ts", "--output=build/playwright/$scenario").directory(frontend.toFile())
        runner.environment()["ICAT_API"] = "http://127.0.0.1:$internal"
        runner.environment()["BROADCAST_API"] = "http://127.0.0.1:$external/api/contests/contest"
        runScenario(runner, scenario)
    }

    private fun runScenario(runner: ProcessBuilder, scenario: String) {
        val report = directory.resolve("$scenario.log")
        val test = runner.redirectErrorStream(true).redirectOutput(report.toFile()).start()
        try {
            assertTrue(test.waitFor(120, TimeUnit.SECONDS), report.readText())
            assertEquals(0, test.exitValue(), report.readText())
        } finally {
            if (test.isAlive) {
                test.descendants().forEach { it.destroyForcibly() }
                test.destroyForcibly().waitFor()
            }
        }
    }

    @Test
    @Tag("browser")
    fun capturedActivityAndMappings() {
        val (internal, external) = ports()
        configure(internal, external)
        referenceSource(directory)
        val frontend = Path.of(System.getProperty("icat.home"))
        api.appendText("\nrequiredWorkers: [main]\ningestion: {settingsFile: settings.json}\nicatDirectory: ${frontend.resolve("build/dist")}")
        val collector = CollectorFixture(directory, internal)
        runApi("serve") { process ->
            awaitStartup(process)
            runBlocking { withMain { awaitCondition { status(internal, "/health/ready") == 200 } } }
            collector.capture(4, "int main() {}\n")
            collector.run("drain")
            process.destroy()
            assertTrue(process.waitFor(10, TimeUnit.SECONDS))
        }
        collector.capture(5, "int main() {\n  return 0;\n}\n")
        collector.run("serve")
        collector.run("drain", success = false)
        collector.capture(6, "int main() {\n  return 1;\n}\n")
        runApi("serve") { process ->
            awaitStartup(process)
            runBlocking { awaitCondition { status(internal, "/health/ready") == 200 } }
            collector.loseReceipt()
            collector.run("drain")
            collector.run("scan")
            collector.ignore()
            AutoAnalystClient("http://127.0.0.1:$internal").use { client ->
                runBlocking {
                    val first = client.edits("practice", limit = 2)
                    assertTrue(client.contestStatus("practice").operations?.latestBatchAt != null)
                    val second = client.edits("practice", offset = requireNotNull(first.nextOffset))
                    val observations = first.items + second.items
                    assertEquals(listOf(240000L, 300000L, 360000L), observations.map { it.contestTimeMs })
                    assertEquals(3, observations.map { it.id }.distinct().size)
                    assertTrue(observations.all { it.observation?.gitTag == "capture-${it.observation?.batchId}" })
                    assertEquals(2, client.activity("practice", problemId = "bridges").totals.edits)
                    val file = client.files("practice").files.single()
                    assertEquals(1, file.inferences.size)
                    assertEquals(1, file.overrides.size)
                }
            }
            browser(frontend, internal, external, "activity")
        }
    }

    @Test
    fun mappingsAndEditsSurviveStagedReplacement() {
        val (internal, external) = ports()
        configure(internal, external)
        referenceSource(directory)
        api.appendText("\nrequiredWorkers: [main]\ningestion: {settingsFile: settings.json}")
        val batch = Json.decodeFromString<EditBatch>(requireNotNull(javaClass.getResource("/contracts/v1/edit-batch.json")).readText())
        val contest = "practice"
        runApi("serve") { process ->
            awaitStartup(process)
            runBlocking { withMain { awaitCondition { status(internal, "/health/ready") == 200 } } }
            process.destroy()
            assertTrue(process.waitFor(10, TimeUnit.SECONDS))
        }
        runApi("serve", "--rebuild-contest") { process ->
            awaitStartup(process)
            AutoAnalystClient("http://127.0.0.1:$internal").use { client ->
                runBlocking {
                    assertTrue(client.contestStatus(contest).stagedGeneration != null)
                    val old = client.timeline(contest).generationId
                    client.submitEdits(contest, "new", batch)
                    val ignore = Json.decodeFromString<MappingWrite>(requireNotNull(javaClass.getResource("/contracts/v1/mapping-write.json")).readText())
                    val infer = MappingWrite("2", "A.cpp", MappingAction.INFER, method = "filename", algorithmVersion = "v1", configHash = "config1", evidence = listOf("A.cpp"))
                    val revision = client.mapFile(contest, "ignore", ignore)
                    assertEquals(revision, client.mapFile(contest, "ignore", ignore))
                    assertEquals(409, assertFailsWith<ApiException> { client.mapFile(contest, "ignore", infer) }.status)
                    assertEquals(400, assertFailsWith<ApiException> { client.mapFile(contest, "invalid", ignore.copy(untilMs = 300000)) }.status)
                    client.mapFile(contest, "unknown", infer)
                    suspend fun file(at: Long? = null) = client.files(contest, "2", at).files.single()
                    assertTrue(file().attribution.ignored)
                    assertFalse(file(400000).attribution.ignored)
                    assertNull(file(299999).attribution.problemId)
                    client.mapFile(contest, "update", infer.copy(problemId = "bridges"))
                    assertTrue(file().attribution.ignored)
                    assertEquals("bridges", file().attribution.inferredProblemId)
                    withMain { awaitCondition { status(internal, "/health/ready") == 200 } }
                    assertTrue(client.timeline(contest).generationId > old)
                    assertTrue(client.timeline(contest, problemId = "bridges").items.none { it.observation != null })
                    assertTrue(file().attribution.ignored)
                    client.mapFile(contest, "clear", ignore.copy(action = MappingAction.CLEAR))
                    assertEquals(1, client.timeline(contest, problemId = "bridges").items.count { it.observation != null })
                    client.mapFile(contest, "assign", ignore.copy(action = MappingAction.ASSIGN, problemId = "bridges"))
                    client.mapFile(contest, "newer", infer.copy(algorithmVersion = "v2"))
                    assertEquals("bridges", file().attribution.problemId)
                    assertEquals(3, file().overrides.size)
                    assertEquals(3, file().inferences.size)
                    client.mapFile(contest, "clear2", ignore.copy(action = MappingAction.CLEAR))
                    assertNull(file().attribution.problemId)
                    assertEquals(7, client.analysisFeed(contest).takeWhile { it !is AnalysisFrame.SyncComplete }.toList().count { it is AnalysisFrame.Mapping })
                }
            }
        }
    }

    @Test
    fun editBatchSurvivesDuplicateDeliveryAndForcedRebuild() {
        val (internal, external) = ports()
        configure(internal, external)
        referenceSource(directory)
        api.appendText("\nrequiredWorkers: [main]\ningestion: {settingsFile: settings.json}")
        val batch = Json.decodeFromString<EditBatch>(requireNotNull(javaClass.getResource("/contracts/v1/edit-batch.json")).readText())
        var generation = 0L
        repeat(2) { pass ->
            val flags = if (pass == 0) emptyArray() else arrayOf("--rebuild-contest")
            runApi("serve", *flags) { process ->
                awaitStartup(process)
                AutoAnalystClient("http://127.0.0.1:$internal").use { client ->
                    runBlocking {
                        withMain { awaitCondition { status(internal, "/health/ready") == 200 } }
                        val before = client.timeline("practice")
                        assertTrue(before.generationId > generation)
                        generation = before.generationId
                        assertEquals(pass, before.items.count { it.observation != null })
                        repeat(2) { assertEquals(1, client.submitEdits("practice", "commit1", batch).count) }
                        val bad = batch.copy(edits = listOf(batch.edits.single().copy(path = "../A.cpp")))
                        assertEquals(409, assertFailsWith<ApiException> { client.submitEdits("practice", "commit1", bad) }.status)
                        assertEquals(400, assertFailsWith<ApiException> { client.submitEdits("practice", "commit2", bad) }.status)
                        val item = client.timeline("practice", "2", "bridges", 300000, 300001).items.single()
                        assertEquals(batch.edits.single(), item.observation?.edit)
                        val report = client.activity("practice")
                        assertEquals(1, report.totals.activeTeams)
                        assertEquals(6L, report.totals.linesAdded)
                        assertEquals(3, report.totals.submissions)
                        assertEquals(2, report.totals.accepted)
                        assertEquals(1, report.totals.rejected)
                        assertEquals(1, client.activity("practice", teamId = "2").totals.submissions)
                        assertEquals(report, client.activity("practice", problemId = "bridges"))
                        assertTrue(client.activity("practice", groupId = "unknown").cells.isEmpty())
                        assertEquals(400, assertFailsWith<ApiException> { client.activity("practice", bucketMs = 0) }.status)
                        assertEquals(item, client.edits("practice").items.single())
                        assertTrue(client.timeline("practice", "1").items.none { it.observation != null })
                        assertTrue(client.timeline("practice", untilMs = 300000).items.none { it.observation != null })
                        assertEquals(1, client.analysisFeed("practice").takeWhile { it !is AnalysisFrame.SyncComplete }.toList().count { it is AnalysisFrame.Edits })
                    }
                }
                process.destroy()
                assertTrue(process.waitFor(10, TimeUnit.SECONDS))
            }
        }
    }

    @Test
    fun analysisFeedReplaysThenFollowsAndResumesAcrossApiRestart() {
        val (internal, external) = ports()
        configure(internal, external)
        referenceSource(directory)
        api.appendText("\nrequiredWorkers: [main]\ningestion: {settingsFile: settings.json}")
        val path = "/api/v1/contests/practice/analysis-feed"
        val note = NoteWrite("first-note", "Ada", AnalystNote("Watch #t2 on #pA", 435000))
        var through = 0L
        lateinit var live: AnalysisFrame.Revision
        runApi("serve") { process ->
            awaitStartup(process)
            assertEquals(503, status(internal, path))
            assertEquals(404, status(external, path))
            AutoAnalystClient("http://127.0.0.1:$internal").use { client ->
                runBlocking {
                    withMain { awaitCondition { status(internal, "/health/ready") == 200 } }
                    awaitCondition { client.workers("practice").sessions.isEmpty() }
                    val replay = mutableListOf<AnalysisFrame.Event>()
                    live = withTimeout(10_000) {
                        client.analysisFeed("practice").first { frame ->
                            when (frame) {
                                is AnalysisFrame.SyncComplete -> {
                                    assertEquals(0, through)
                                    through = frame.throughSequence
                                    assertEquals((1L..through).toList(), replay.map { it.sequence })
                                    client.createNote("practice", note)
                                    false
                                }

                                is AnalysisFrame.Event -> if (through == 0L) {
                                    replay.add(frame)
                                    false
                                } else {
                                    true
                                }
                            }
                        } as AnalysisFrame.Revision
                    }
                    assertEquals(AnalysisFrame.Activated(1, 1), replay.first())
                    assertEquals(client.contestState("practice"), replay.filterIsInstance<AnalysisFrame.State>().single().data)
                    assertEquals(client.submissions("practice"), replay.filterIsInstance<AnalysisFrame.Submission>().map { it.data })
                    assertEquals(REFERENCE_COMMENTARY_COUNT, replay.filterIsInstance<AnalysisFrame.Revision>().size)
                    assertEquals(1, replay.filterIsInstance<AnalysisFrame.Standings>().single().revision)
                    assertTrue(replay.any { it is AnalysisFrame.Workers })
                    assertEquals(through + 1, live.sequence)
                    assertEquals(client.createNote("practice", note), live.data)
                    assertEquals(AnalysisFrame.SyncComplete(live.sequence), client.analysisFeed("practice", live.sequence).first())
                    assertEquals(404, assertFailsWith<ApiException> { client.analysisFeed("other").first() }.status)
                    for (after in listOf("-1", "abc", "0&after=2", (live.sequence + 1).toString())) {
                        assertEquals(400, status(internal, "$path?after=$after"))
                    }
                }
            }
            process.destroy()
            assertTrue(process.waitFor(10, TimeUnit.SECONDS))
        }
        runApi("serve") { process ->
            awaitStartup(process)
            AutoAnalystClient("http://127.0.0.1:$internal").use { client ->
                runBlocking {
                    awaitCondition { status(internal, "/health/ready") == 200 }
                    val received = mutableListOf<AnalysisFrame>()
                    withTimeout(10_000) {
                        client.analysisFeed("practice", through).first {
                            received.add(it)
                            it is AnalysisFrame.SyncComplete
                        }
                    }
                    assertEquals(listOf<AnalysisFrame>(live, AnalysisFrame.SyncComplete(live.sequence)), received)
                }
            }
            process.destroy()
            assertTrue(process.waitFor(10, TimeUnit.SECONDS))
        }
    }

    @Test
    fun stagedReplaySurvivesRestartAndKeepsCursorsPrivate() {
        val (internal, external) = ports()
        configure(internal, external)
        val source = referenceSource(directory)
        val observations = runBlocking { normalize(source.replay()) }
        val through = observations.size.toLong()
        val updates = observations.mapIndexed { index, event -> WorkerFrame.Update(index + 1L, event.data) }
        val expected = updates + WorkerFrame.SyncComplete(through)
        api.appendText("\ningestion: {settingsFile: settings.json}")
        var stored: Generation? = null
        repeat(2) {
            runApi("serve") { process ->
                awaitStartup(process)
                assertContains(logs, "generation_staged")
                verifyReplayContract("http://127.0.0.1:$internal")
                AutoAnalystClient("http://127.0.0.1:$internal").use { client ->
                    runBlocking {
                        val generation = client.generations("practice").single()
                        if (stored == null) {
                            verifyAnalysisContract(client)
                            stored = generation
                        }
                        assertEquals(stored, generation)
                        val id = generation.id
                        assertEquals(Generation(id, GenerationState.STAGED, through, through), client.generation("practice", id))
                        assertEquals(expected, client.eventFeed("practice", id).toList())
                        assertEquals(expected.drop(2), client.eventFeed("practice", id, 2).toList())
                        assertEquals(listOf(expected.last()), client.eventFeed("practice", id, through).toList())
                        for (cursor in listOf(-1L, through + 1)) {
                            val failure = assertFailsWith<ApiException> { client.eventFeed("practice", id, cursor).toList() }
                            assertEquals(400, failure.status)
                            assertEquals("invalid_cursor", failure.error?.code)
                        }
                        assertEquals(404, assertFailsWith<ApiException> { client.generation("missing", id) }.status)
                        assertEquals(404, assertFailsWith<ApiException> { client.eventFeed("practice", id + 1).toList() }.status)
                        val base = "/api/v1/contests/practice/generations"
                        for (path in listOf(base, "$base/$id", "$base/$id/event-feed")) {
                            assertEquals(404, status(external, path))
                        }
                        for (cursor in listOf("abc", "0&after=1", "9223372036854775808")) {
                            assertEquals(400, status(internal, "$base/$id/event-feed?after=$cursor"))
                        }
                        assertEquals(503, status(internal, "/api/v1/contests/practice/submissions"))
                    }
                }
                process.destroy()
                assertTrue(process.waitFor(10, TimeUnit.SECONDS))
            }
        }
        val file = directory.resolve("contest.ndjson")
        file.writeText(file.readText().replace("Practice Contest", "Updated contest"))
        runApi("serve") { process ->
            awaitStartup(process)
            AutoAnalystClient("http://127.0.0.1:$internal").use { client ->
                runBlocking {
                    val generations = client.generations("practice")
                    assertEquals(listOf(GenerationState.STAGED, GenerationState.ABORTED), generations.map { it.state })
                    val old = requireNotNull(stored).id
                    assertEquals(GenerationState.ABORTED, client.generation("practice", old).state)
                    assertEquals(410, assertFailsWith<ApiException> { client.eventFeed("practice", old).toList() }.status)
                }
            }
            process.destroy()
            assertTrue(process.waitFor(10, TimeUnit.SECONDS))
        }
        file.appendText("\n{SENSITIVE_VALUE}\n")
        runApi("serve") { process ->
            assertTrue(process.waitFor(15, TimeUnit.SECONDS))
            assertEquals(1, process.exitValue(), logs)
            assertContains(logs, "invalid_clics_event")
            assertFalse("generation_staged" in logs)
        }
    }

    @Test
    fun packagedApiDiscoversCdsPluginsOffline() {
        configure(8100, 8099)
        api.appendText("\ningestion: {settingsFile: settings.json, credentialsFile: credentials.json, tuningFiles: [rules.json]}")
        directory.resolve("credentials.json").writeText("""{"secret":"SENSITIVE_VALUE"}""")
        directory.resolve("rules.json").writeText("""[{"type":"overrideGroups","rules":{}}]""")
        val file = directory.resolve("settings.json")
        val ref = "\$creds.secret"
        for (settings in listOf(
            """{"type":"clics","feeds":[{"source":"https://example.invalid","contestId":"007"}]}""",
            """{"type":"pcms","source":"https://example.invalid"}""",
            """{"type":"cf","contestId":7,"apiKey":"$ref","apiSecret":"$ref"}""",
        )) {
            file.writeText(settings)
            runApi("validate-config") { process ->
                assertTrue(process.waitFor(10, TimeUnit.SECONDS))
                assertEquals(0, process.exitValue(), logs)
                assertContains(logs, "configuration_valid")
            }
        }
        directory.resolve("credentials.json").writeText("{}")
        runApi("validate-config") { process ->
            assertTrue(process.waitFor(10, TimeUnit.SECONDS))
            assertEquals(2, process.exitValue(), logs)
            assertContains(logs, "settings.json")
        }
    }

    @Test
    fun pcmsPollsPreserveGoodStateAndAppendOnlyChanges() {
        val reference = runBlocking { referenceSource(directory).replay().map { it.data } }
        val (internal, external) = ports()
        configure(internal, external)
        val xml = requireNotNull(javaClass.getResource("/pcms.xml")).readText()
        val file = directory.resolve("pcms.xml")
        file.writeText(xml)
        directory.resolve("advanced.json").writeText(requireNotNull(javaClass.getResource("/advanced.json")).readText())
        directory.resolve("settings.json").writeText("""{"type":"pcms","source":"pcms.xml"}""")
        api.appendText("\ningestion: {settingsFile: settings.json, tuningFiles: [advanced.json]}")
        api.appendText("\nrequiredWorkers: [main, gate]\nsynchronization: {fullReloadInterval: 250ms, initialDataTimeout: 1ms, inactivityTimeout: 1ms}")
        runApi("serve") { process ->
            awaitStartup(process)
            AutoAnalystClient("http://127.0.0.1:$internal").use { client ->
                runBlocking {
                    awaitCondition { client.generations("practice").isNotEmpty() }
                    val first = client.generations("practice").single()
                    assertEquals(4L, first.throughSequence)
                    val frames = client.eventFeed("practice", first.id).toList().filterIsInstance<WorkerFrame.Update>()
                    verifyReferenceState(reference, frames.map { it.data })
                    withMain {
                        awaitCondition { client.workers("practice").sessions.singleOrNull()?.progress?.committedThrough == first.throughSequence }
                        assertEquals(503, status(internal, "/health/ready"))
                        // The plugin caches the main XML document for five seconds.
                        assertTrue(file.toFile().delete())
                        awaitCondition { client.contestStatus("practice").synchronization?.requestFailed == true }
                        assertEquals(first, client.generations("practice").single())
                        assertEquals(503, status(internal, "/health/ready"))
                        file.writeText(xml.replace("accepted=\"no\" outcome=\"wrong-answer\"", "accepted=\"yes\""))
                        awaitCondition { client.generation("practice", first.id).bufferedCount == 1L }
                        assertEquals(first.copy(bufferedCount = 1), client.generation("practice", first.id))
                        assertEquals(listOf<WorkerFrame>(WorkerFrame.SyncComplete(4)), client.eventFeed("practice", first.id, 4).toList())
                        assertEquals(503, status(internal, "/api/v1/contests/practice/submissions"))
                        val gate = client.register("practice", WorkerRegistration("gate", "gate-reg", false, emptyList()))
                        client.completeWork("practice", first.id, "gate", CheckpointWrite(gate.sessionId, SequenceRange(1, 4), emptyList()))
                        awaitCondition { status(internal, "/health/ready") == 200 }
                        assertEquals(first.copy(state = GenerationState.ACTIVE, throughSequence = 5), client.generation("practice", first.id))
                        assertEquals(WorkerFrame.SyncComplete(5, 4), client.eventFeed("practice", first.id, 4).toList().last())
                        assertEquals(frames + WorkerFrame.SyncComplete(4), client.eventFeed("practice", first.id, through = 4).toList())
                        for (bound in listOf(3L, 6L)) {
                            assertEquals(400, assertFailsWith<ApiException> { client.eventFeed("practice", first.id, through = bound).toList() }.status)
                        }
                        val history = client.submissionHistory("practice", "101")
                        assertEquals(listOf("WA", "AC"), history.map { (it.submission.result as Result.Icpc).verdict.shortName })
                        assertEquals(5, history.last().sequence)
                        awaitCondition { client.activeScoreboard("practice").throughSequence == 5L }
                        val solves = client.commentary("practice", includeRetracted = true).filter { it.ruleId == "ProblemFirstSolved" }
                        assertEquals(2, solves.size)
                        val displaced = solves.single { it.content.retracted }
                        assertEquals("submission:102", displaced.logicalKey)
                        assertEquals("submission:101", solves.single { !it.content.retracted }.logicalKey)
                        BroadcastChecks(external, directory).verifyAutomaticCorrection(displaced.id, solves.single { !it.content.retracted }.id)
                        val revisions = client.commentaryHistory("practice", displaced.id)
                        assertEquals(listOf(false, true), revisions.map { it.content.retracted })
                        assertTrue(revisions.all { it.content.submissionIds == listOf("102") && it.enteredFeedAt == displaced.enteredFeedAt })
                        val update = client.eventFeed("practice", first.id, first.throughSequence).toList()
                            .filterIsInstance<WorkerFrame.Update>().single().data as Run
                        assertEquals("101", update.id)
                        assertEquals("AC", (update.result as Result.Icpc).verdict.shortName)
                        assertEquals(false, client.contestStatus("practice").synchronization?.requestFailed)
                        assertEquals(update, client.submissions("practice").single { it.id == "101" })
                        val analysis = withTimeout(10_000) {
                            client.analysisFeed("practice").takeWhile { it !is AnalysisFrame.SyncComplete }.toList()
                        }
                        val messages = analysis.filterIsInstance<AnalysisFrame.Revision>().map { it.data }
                        assertEquals(revisions, messages.filter { it.id == displaced.id })
                        assertTrue(solves.all { it in messages })
                        assertEquals(update, analysis.filterIsInstance<AnalysisFrame.Submission>().single { it.data.id == "101" }.data)
                        assertEquals(5, analysis.filterIsInstance<AnalysisFrame.Standings>().last().throughSequence)
                    }
                }
            }
            process.destroy()
            assertTrue(process.waitFor(10, TimeUnit.SECONDS))
        }
    }

    private fun String.attach(id: String) = replace("\"language_id\"", """"files":[{"href":"$id.zip","mime":"application/zip"}],"language_id"""")

    private fun archive(id: String, text: String) {
        java.nio.file.Files.write(directory.resolve("$id.zip"), sourceZip("main.cpp" to text.encodeToByteArray()))
    }

    private fun runJob(yaml: String, expectedExit: Int = 0): RecomputeReport {
        val file = directory.resolve("recomputation").createDirectories().resolve("job.yaml")
        file.writeText(yaml)
        val executable = Path.of(System.getProperty("katalyzer.home"), "bin", "katalyzer")
        val builder = ProcessBuilder(executable.toString(), "recompute", "--config", file.toString())
        builder.environment()["JAVA_HOME"] = System.getProperty("java.home")
        val output = directory.resolve("job.log")
        val child = builder.redirectErrorStream(true).redirectOutput(output.toFile()).start()
        try {
            assertTrue(child.waitFor(15, TimeUnit.SECONDS), output.readText())
            assertEquals(expectedExit, child.exitValue(), output.readText())
            return Json.decodeFromString(output.readText().trim().lines().last())
        } finally {
            if (child.isAlive) child.destroyForcibly().waitFor()
        }
    }

    @Test
    fun packagedRecomputeUsesEarlierContextAndLeavesWorkersAndLiveCheckpointsAlone() {
        val (internal, external) = ports()
        configure(internal, external)
        referenceSource(directory)
        api.appendText("\nrequiredWorkers: [main]\ningestion: {settingsFile: settings.json}\nsources: {enabled: true}")
        val feed = directory.resolve("contest.ndjson")
        val lines = feed.readText().trim().lines().toMutableList()
        lines[10] = lines[10].attach("101")
        lines[14] = lines[14].attach("103")
        feed.writeText(lines.joinToString("\n", postfix = "\n"))
        archive("101", "a\nb\nc")
        archive("103", "a\nB\nc")
        val example = requireNotNull(javaClass.getResource("/small-fix.yaml")).readText()
        runApi("serve") { process ->
            awaitStartup(process)
            assertEquals(404, status(external, "/api/v1/contests/practice/recomputation-jobs"))
            AutoAnalystClient("http://127.0.0.1:$internal").use { client ->
                runBlocking {
                    withMain {
                        awaitCondition { status(internal, "/health/ready") == 200 }
                        awaitCondition { listOf("101", "103").all { client.submissionFiles("practice", it).status == SourceStatus.AVAILABLE } }
                        val owner = client.workers("practice").sessions.single()
                        val original = client.commentary("practice")
                        val broadcast = BroadcastChecks(external, directory)
                        val public = broadcast.replayedMessages()
                        // The example starts at minute ten, after the WA at minute three.
                        val preview = runJob(example)
                        assertEquals(fixture("recompute-report"), Json.encodeToJsonElement(RecomputeReport.serializer(), preview))
                        assertEquals(original, client.commentary("practice"))
                        assertEquals(public, broadcast.replayedMessages())
                        val apply = example.replace("review-fixes-01", "fixes-02").replace("dryRun: true", "dryRun: false")
                        val expected = preview.copy(jobId = "fixes-02", dryRun = false)
                        repeat(2) { assertEquals(expected, runJob(apply)) }
                        val fix = client.commentary("practice").single { it.ruleId == "SmallFixAfterAccepted" }
                        assertEquals("submission:103", fix.logicalKey)
                        assertEquals(listOf(fix.content.message), broadcast.replayedMessages()[fix.id])
                        assertEquals(listOf(fix), client.commentaryHistory("practice", fix.id))
                        val same = client.workers("practice").sessions.single()
                        assertEquals(owner.sessionId, same.sessionId)
                        assertEquals(owner.progress, same.progress)
                        val rerun = runJob(apply.replace("fixes-02", "again").replace("SmallFixAfterAccepted", "ProblemFirstSolved"))
                        assertEquals(1, rerun.evaluated)
                        assertTrue(rerun.changes.isEmpty())
                        val combined = runJob(
                            "configDirectory: ..\nrecomputation: {jobId: all-rules}\n" +
                                "rules:\n" + listOf("main", "sources").joinToString("") {
                                    requireNotNull(javaClass.getResource("/$it.yaml")).readText().substringAfter("rules:\n").trimEnd() + "\n"
                                },
                        )
                        assertTrue(combined.dryRun)
                        assertTrue(combined.evaluated > original.size)
                        assertTrue(combined.changes.isEmpty(), combined.toString())
                        assertEquals(original + fix, client.commentary("practice"))
                    }
                }
            }
            process.destroy()
            assertTrue(process.waitFor(10, TimeUnit.SECONDS))
        }
    }

    @Test
    fun optionalSourceWorkerRecoversAGapAndReusesBothKindsOfResult() {
        val (internal, external) = ports()
        configure(internal, external)
        referenceSource(directory)
        api.appendText("\nrequiredWorkers: [main]\ningestion: {settingsFile: settings.json}\nsources: {enabled: true, retries: 0}")
        val feed = directory.resolve("contest.ndjson")
        val lines = feed.readText().trim().lines().toMutableList()
        val end = lines.removeLast()
        for (i in 1..2) {
            val id = (103 + i).toString()
            lines += lines[14].replace("103", id).replace("0:12:", "0:${12 + i}:").replace("\"15\"", "\"${15 + 2 * i}\"").attach(id)
            lines += lines[15].replace("103", id).replace("203", (203 + i).toString()).replace("0:12:", "0:${12 + i}:").replace("\"16\"", "\"${16 + 2 * i}\"")
        }
        lines += end.replace("\"17\"", "\"21\"")
        lines[10] = lines[10].attach("101")
        lines[14] = lines[14].attach("103")
        feed.writeText(lines.joinToString("\n", postfix = "\n"))
        archive("101", "a\nb\nc")
        archive("104", "a\nb\nC")
        archive("105", "A\nB\nC")

        val log = directory.resolve("sources.log")
        AutoAnalystClient("http://127.0.0.1:$internal").use { client ->
            suspend fun progress() = client.workers("practice").sessions.singleOrNull { it.workerId == "sources" }?.progress
            suspend fun fixes() = client.commentary("practice").filter { it.ruleId == "SmallFixAfterAccepted" }.sortedBy { it.id }
            var original = emptyList<Commentary>()
            runApi("serve") { process ->
                awaitStartup(process)
                runBlocking {
                    withSources {
                        awaitCondition {
                            val state = progress() ?: return@awaitCondition false
                            val gap = state.incomplete.singleOrNull() ?: return@awaitCondition false
                            state.committedThrough > 0 && gap.fromSequence == gap.throughSequence && gap.throughSequence < state.headSequence
                        }
                        withMain { awaitCondition { status(internal, "/health/ready") == 200 } }
                        assertEquals(SourceStatus.FAILED, client.submissionFiles("practice", "103").status)
                        assertEquals("submission:104", fixes().single().logicalKey)
                        val example = requireNotNull(javaClass.getResource("/small-fix.yaml")).readText()
                        val deferred = runJob(example, expectedExit = 3)
                        assertEquals("submission:103", deferred.deferred.single().subject)
                        assertTrue(deferred.changes.isEmpty())
                        assertEquals(2, deferred.evaluated)
                        assertEquals("submission:104", fixes().single().logicalKey)
                    }
                    awaitCondition { progress() == null }
                    archive("103", "a\nB\nc")
                    client.retrySubmissionFiles("practice", "103")
                    withSources {
                        awaitCondition { progress()?.lag == 0L }
                        original = fixes()
                        assertEquals(listOf("submission:104", "submission:103"), original.map { it.logicalKey })
                    }
                }
                process.destroy()
                assertTrue(process.waitFor(10, TimeUnit.SECONDS))
            }
            runApi("serve", "--rebuild-contest") { process ->
                awaitStartup(process)
                runBlocking {
                    awaitCondition { client.contestStatus("practice").stagedGeneration != null }
                    withSources {
                        awaitCondition { progress()?.lag == 0L }
                        assertEquals(3, log.readText().lines().count { "source_result_reused" in it })
                        withMain { awaitCondition { status(internal, "/health/ready") == 200 } }
                        assertEquals(original, fixes())
                    }
                }
                process.destroy()
                assertTrue(process.waitFor(10, TimeUnit.SECONDS))
            }
        }
    }

    private fun httpSource(fixture: ClicsFixture) {
        directory.resolve("settings.json").writeText(
            """{"type":"clics","feeds":[{"source":"${fixture.url}","contestId":"practice"}]}""",
        )
    }

    @Test
    fun sourceArchivesDoNotBlockActivationAndSurviveRebuildAndManualRetry() {
        val (internal, external) = ports()
        val db = TestDatabase()
        configure(internal, external, db)
        ClicsFixture().use { upstream ->
            val sources = SourceFixture(upstream)
            httpInput(upstream, "consistencyCheckInterval: 60s")
            api.appendText("\nrequiredWorkers: [main]\nsources: {enabled: true, concurrency: 1, retries: 1}")
            val base = "http://127.0.0.1:$internal"
            val path = "/api/v1/contests/practice/submissions/101/files"
            AutoAnalystClient(base).use { client ->
                suspend fun files(id: String = "101") = client.submissionFiles("practice", id)
                sources.replay()
                runApi("serve") { process ->
                    awaitStartup(process)
                    runBlocking {
                        awaitCondition { client.contestStatus("practice").stagedGeneration != null }
                        val staged = client.generations("practice").single()
                        assertEquals(SourceStatus.DOWNLOADING, client.submissionFiles("practice", "101", staged.id).status)
                        assertEquals(503, status(internal, path))
                        awaitCondition { sources.first.get() == 1 }
                        withMain { awaitCondition { status(internal, "/health/ready") == 200 } }
                        assertEquals(SourceStatus.DOWNLOADING, files().status)
                        assertEquals(SourceStatus.UNAVAILABLE, files("103").status)
                        assertEquals(404, assertFailsWith<ApiException> { files("absent") }.status)
                        assertEquals(404, status(external, path))
                        assertEquals(404, status(external, "/api/contests/contest/submissions/101/files/0"))
                        assertFalse("SENSITIVE_VALUE" in client.eventFeed("practice", staged.id).toList().toString())
                        sources.releaseFirst.countDown()
                        awaitCondition { files().status == SourceStatus.FAILED }
                        assertEquals(2, sources.failed.get())
                        assertEquals(1, sources.peak.get())
                        assertEquals(SourceStatus.AVAILABLE, files("102").status)
                        val operations = requireNotNull(client.contestStatus("practice").operations)
                        assertEquals(1L, operations.failedSources)
                        assertTrue(operations.artifactBytes > 0)
                        assertEquals(404, assertFailsWith<ApiException> { client.submissionArchive("practice", "101", 0) }.status)
                        assertContains(logs, "source_failed")
                    }
                    process.destroy()
                    assertTrue(process.waitFor(10, TimeUnit.SECONDS))
                }

                // The old socket handler must not consume the next replay's first event.
                assertTrue(upstream.firstFeedClosed.await(5, TimeUnit.SECONDS))
                sources.replay(fixed = true)
                runApi("serve", "--rebuild-contest") { process ->
                    awaitStartup(process)
                    runBlocking {
                        withMain { awaitCondition { status(internal, "/health/ready") == 200 } }
                        assertEquals(SourceStatus.FAILED, files().status)
                        assertEquals(0, sources.retry.get())
                        val command = ProcessBuilder("curl", "-q", "--noproxy", "*", "--fail-with-body", "-X", "POST", "$base$path/retry").start()
                        assertTrue(command.waitFor(5, TimeUnit.SECONDS))
                        assertEquals(0, command.exitValue())
                        val body = command.inputStream.bufferedReader().readText()
                        assertEquals(fixture("submission-files"), Json.parseToJsonElement(body))
                        val response = Json.decodeFromString<SubmissionFiles>(body)
                        assertEquals(SourceStatus.DOWNLOADING, response.status)
                        awaitCondition { sources.retry.get() == 1 }
                        assertEquals(response, client.retrySubmissionFiles("practice", "101"))
                        sources.releaseRetry.countDown()
                        awaitCondition { files().status == SourceStatus.AVAILABLE }
                        val manifest = files()
                        assertEquals(listOf(inspectArchive(sources.bytes), inspectArchive(sources.bytes)), manifest.archives)
                        assertEquals(manifest, client.retrySubmissionFiles("practice", "101"))
                        assertContentEquals(sources.bytes, client.submissionArchive("practice", "101", 1))
                        assertEquals(2, sources.first.get())
                        assertEquals(1, sources.retry.get())
                        assertEquals(404, assertFailsWith<ApiException> { client.submissionArchive("practice", "101", 2) }.status)
                        assertEquals(400, assertFailsWith<ApiException> { client.submissionArchive("practice", "101", -1) }.status)
                        assertEquals(410, assertFailsWith<ApiException> { client.submissionFiles("practice", "101", 1) }.status)
                    }
                    process.destroy()
                    assertTrue(process.waitFor(10, TimeUnit.SECONDS))
                }
                db.source.connection.use { connection ->
                    connection.createStatement().use { statement ->
                        statement.executeQuery("SELECT count(*) FROM source_artifact").use {
                            assertTrue(it.next())
                            assertEquals(1, it.getInt(1))
                        }
                    }
                }
            }
        }
    }

    private fun httpInput(fixture: ClicsFixture, timers: String) {
        httpSource(fixture)
        api.appendText("\ningestion: {settingsFile: settings.json}\nsynchronization: {$timers}")
    }

    private suspend fun awaitCondition(predicate: suspend () -> Boolean) {
        try {
            withTimeout(12_000) {
                while (!predicate()) delay(40)
            }
        } catch (e: Exception) {
            throw AssertionError(logs, e)
        }
    }

    @Test
    fun httpTargetMustMatchSimultaneouslyAndLiveChecksAreDiagnostic() {
        val reference = runBlocking { referenceSource(directory).replay().map { it.data } }
        val (internal, external) = ports()
        configure(internal, external)
        ClicsFixture().use { upstream ->
            httpInput(upstream, "consistencyCheckInterval: 300ms")
            val lines = upstream.lines
            upstream.feed.addAll(lines.take(12))
            val wrong = lines[11].replace("\"WA\"", "\"AC\"").replace("\"12\"", "\"18\"")
            val restore = lines[11].replace("\"12\"", "\"19\"")
            runApi("serve") { process ->
                awaitStartup(process)
                AutoAnalystClient("http://127.0.0.1:$internal").use { client ->
                    runBlocking {
                        suspend fun sync() = requireNotNull(client.contestStatus("practice").synchronization)
                        awaitCondition { sync().phase == "matching" }
                        assertEquals(503, status(internal, "/health/ready"))
                        assertTrue(client.generations("practice").isEmpty())
                        upstream.feed.add(wrong)
                        upstream.feed.addAll(lines.drop(12))
                        awaitCondition { sync().sample == listOf("submission/101") }
                        assertEquals(1, upstream.requests.get())
                        assertTrue(client.generations("practice").isEmpty())
                        upstream.feed.add(restore)
                        awaitCondition { sync().phase == "live" }
                        assertTrue(sync().lastUpdateAt != null && sync().lastSuccessfulCheckAt != null)
                        withMain {
                            awaitCondition { status(internal, "/health/ready") == 200 }
                            val candidate = client.generations("practice").single()
                            val frames = client.eventFeed("practice", candidate.id).toList().filterIsInstance<WorkerFrame.Update>()
                            val changes = frames.map { it.data }.filterIsInstance<Run>().filter { it.id == "101" }
                            verifyReferenceState(reference, frames.map { it.data })
                            assertEquals(listOf("WA", "AC", "WA"), changes.map { (it.result as Result.Icpc).verdict.shortName })
                            upstream.fail = true
                            awaitCondition { sync().requestFailed }
                            assertEquals(0, sync().persistent)
                            upstream.rest = lines - lines[11] + wrong
                            upstream.fail = false
                            awaitCondition { sync().persistent == 1 }
                            assertEquals(candidate, client.generations("practice").single())
                            upstream.feed.add(wrong.replace("\"18\"", "\"20\""))
                            awaitCondition { sync().discrepancies == 0 }
                            assertEquals(candidate.throughSequence + 1, client.generation("practice", candidate.id).throughSequence)
                        }
                    }
                }
                process.destroy()
                assertTrue(process.waitFor(10, TimeUnit.SECONDS))
            }
        }
    }

    @Test
    fun httpThawReadsCurrentResultsWithoutRequiringAnotherStreamEvent() {
        val (internal, external) = ports()
        configure(internal, external)
        ClicsFixture().use { upstream ->
            httpInput(upstream, "consistencyCheckInterval: 250ms")
            api.writeText(api.readText().replace("settings.json}", "settings.json, tuningFiles: [tuning.json]}"))
            directory.resolve("tuning.json").writeText(
                """[{"type":"overrideContestSettings","name":"Tuned","freezeTimeSeconds":420}]""",
            )
            upstream.rest = upstream.lines.map { it.replace("\"formal_name\":\"North University\"", "\"formal_name\":\"North University\",\"country\":\"CA\"") }
            upstream.feed.addAll(upstream.rest)
            runApi("serve") { process ->
                awaitStartup(process)
                AutoAnalystClient("http://127.0.0.1:$internal").use { client ->
                    runBlocking {
                        awaitCondition { client.generations("practice").isNotEmpty() }
                        val first = client.generations("practice").single()
                        suspend fun runs(after: Long) = client.eventFeed("practice", first.id, after).toList()
                            .filterIsInstance<WorkerFrame.Update>().map { it.data }.filterIsInstance<Run>()
                        val hidden = runs(0).filter { it.contestTimeMs >= 420000 }
                        assertEquals(2, hidden.size)
                        assertTrue(hidden.all { it.result is Result.Pending && it.testedTimeMs == null })
                        withMain {
                            awaitCondition { status(internal, "/health/ready") == 200 }
                            assertTrue(client.submissions("practice").filter { it.contestTimeMs >= 420000 }.all { it.result is Result.Pending })
                            upstream.rest = upstream.rest.map { it.replace("\"ended\":", "\"thawed\":\"2024-04-18T15:01:00Z\",\"ended\":") }
                            awaitCondition { client.generation("practice", first.id).throughSequence == first.throughSequence + 2 }
                            assertEquals(listOf("AC", "AC"), runs(first.throughSequence).map { (it.result as Result.Icpc).verdict.shortName })
                        }
                    }
                }
                process.destroy()
                assertTrue(process.waitFor(10, TimeUnit.SECONDS))
            }
        }
    }

    @Test
    fun transparentReconnectReportsDifferencesUntilOperatorRebuild() {
        val (internal, external) = ports()
        configure(internal, external)
        api.appendText("\nrequiredWorkers: [main]")
        ClicsFixture().use { upstream ->
            httpInput(upstream, "consistencyCheckInterval: 250ms")
            upstream.feed.addAll(upstream.lines)
            val changed = upstream.lines.toMutableList()
            changed[11] = changed[11].replace("\"WA\"", "\"AC\"")
            runApi("serve") { process ->
                awaitStartup(process)
                AutoAnalystClient("http://127.0.0.1:$internal").use { client ->
                    runBlocking {
                        withMain { awaitCondition { status(internal, "/health/ready") == 200 } }
                        val before = client.contestState("practice")
                        val messages = client.commentary("practice")
                        upstream.disconnect()
                        upstream.rest = changed
                        // The replay omits the changed judgement and reuses every
                        // other token. The loader retains its previous verdict.
                        upstream.feed.addAll(changed.filterIndexed { index, _ -> index != 11 })
                        awaitCondition { upstream.connections.get() >= 2 && upstream.feed.isEmpty() }
                        awaitCondition { client.contestStatus("practice").synchronization?.persistent == 1 }
                        val sync = checkNotNull(client.contestStatus("practice").synchronization)
                        assertEquals(listOf("submission/101"), sync.sample)
                        assertTrue(checkNotNull(sync.discrepancyAgeMs) > 0)
                        assertContains(logs, "persistent_clics_differences")
                        assertEquals(before, client.contestState("practice"))
                        assertEquals(listOf(before.generation), client.generations("practice"))
                        assertEquals(messages, client.commentary("practice"))
                    }
                }
                process.destroy()
                assertTrue(process.waitFor(10, TimeUnit.SECONDS))
            }
        }
        // The restarted process gets a fresh connection with its own replay.
        // A closing HTTP handler must never consume the next client's prefix.
        ClicsFixture().use { upstream ->
            val changed = upstream.lines.toMutableList()
            changed[11] = changed[11].replace("\"WA\"", "\"AC\"")
            upstream.rest = changed
            upstream.feed.addAll(changed)
            httpSource(upstream)
            runApi("serve", "--rebuild-contest") { process ->
                awaitStartup(process)
                AutoAnalystClient("http://127.0.0.1:$internal").use { client ->
                    runBlocking {
                        awaitCondition { client.contestStatus("practice").synchronization?.phase == "live" }
                        assertEquals(1, client.contestState("practice").generation.id)
                        withMain { awaitCondition { status(internal, "/health/ready") == 200 } }
                        assertEquals(2, client.contestState("practice").generation.id)
                        assertEquals(0, client.contestStatus("practice").synchronization?.discrepancies)
                        val solve = client.commentary("practice").single { it.ruleId == "ProblemFirstSolved" }
                        assertEquals("submission:101", solve.logicalKey)
                    }
                }
                process.destroy()
                assertTrue(process.waitFor(10, TimeUnit.SECONDS))
            }
        }
    }

    @Test
    fun startupTimeoutsExitWithoutStaging() {
        val db = TestDatabase()
        val source = referenceSource(directory)
        runBlocking {
            Database.open(DatabaseConfig(db.name, "postgres", directory.resolve("secret"), port = db.port), Secret("test")).use { database ->
                val staged = GenerationStore(database, "practice").stage(source.replay())
                database.activate("practice", staged)
            }
        }
        for (phase in listOf("initial_data", "matching")) {
            val (internal, external) = ports()
            configure(internal, external, db)
            ClicsFixture().use { upstream ->
                if (phase == "matching") upstream.feed.addAll(upstream.lines.take(12))
                val initial = if (phase == "matching") "8s" else "500ms"
                httpInput(upstream, "initialDataTimeout: $initial, inactivityTimeout: 400ms")
                runApi("serve", "--rebuild-contest") { process ->
                    assertTrue(process.waitFor(16, TimeUnit.SECONDS), logs)
                    assertEquals(4, process.exitValue(), logs)
                    assertContains(logs, "synchronization_timeout")
                    assertContains(logs, phase)
                    assertFalse("generation_staged" in logs)
                    db.source.connection.use { connection ->
                        connection.createStatement().use { statement ->
                            statement.executeQuery("SELECT id, state FROM generation").use { rows ->
                                assertTrue(rows.next())
                                assertEquals(1, rows.getLong(1))
                                assertEquals("active", rows.getString(2))
                                assertFalse(rows.next())
                            }
                        }
                    }
                }
            }
        }
    }

    private fun configure(internal: Int, external: Int, db: TestDatabase = TestDatabase()) {
        directory.resolve("common.yaml").writeText("contestId: practice\ntimeZone: UTC\napiUrl: http://127.0.0.1:$internal")
        directory.resolve("secret").writeText("SENSITIVE_VALUE")
        api.writeText(
            """
            internal: {port: $internal}
            external: {port: $external}
            shutdownGracePeriod: 2s
            database: {name: ${db.name}, port: ${db.port}, user: postgres, passwordFile: secret}
            """.trimIndent(),
        )
    }

    private fun runApi(command: String, vararg options: String, verify: (Process) -> Unit) {
        val executable = Path.of(System.getProperty("api.home"), "bin", "api")
        val builder = ProcessBuilder(executable.toString(), command, "--config", directory.toString(), *options)
        builder.environment()["JAVA_HOME"] = System.getProperty("java.home")
        val process = builder.redirectErrorStream(true).redirectOutput(output.toFile()).start()
        try {
            verify(process)
            assertFalse("SENSITIVE_VALUE" in logs)
            assertTrue(logs.trim().lines().all { it.startsWith("{") && it.endsWith("}") }, logs)
        } finally {
            if (process.isAlive) process.destroyForcibly().waitFor()
        }
    }

    private fun status(port: Int, path: String, hostPort: Int = port): Int = Socket().use { socket ->
        socket.connect(InetSocketAddress("127.0.0.1", port), 2000)
        socket.soTimeout = 7000
        val request = "GET $path HTTP/1.1\r\nHost: 127.0.0.1:$hostPort\r\nConnection: close\r\n\r\n"
        socket.getOutputStream().write(request.toByteArray())
        socket.getInputStream().bufferedReader().readLine().split(' ')[1].toInt()
    }
}
