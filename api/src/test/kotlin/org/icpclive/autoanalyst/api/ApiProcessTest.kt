package org.icpclive.autoanalyst.api

import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import org.icpclive.autoanalyst.client.ApiException
import org.icpclive.autoanalyst.client.AutoAnalystClient
import org.icpclive.autoanalyst.model.ContestStatus
import org.icpclive.autoanalyst.model.v1.Generation
import org.icpclive.autoanalyst.model.v1.GenerationState
import org.icpclive.autoanalyst.model.v1.WorkerFrame
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.io.TempDir
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.nio.file.Path
import java.util.concurrent.TimeUnit
import kotlin.io.path.appendText
import kotlin.io.path.readText
import kotlin.io.path.writeText
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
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
        runApi("serve") { process ->
            awaitStartup(process)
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
    fun internalContractMatchesThePackagedApi() {
        val (internal, external) = ports()
        configure(internal, external)
        runApi("serve") { process ->
            awaitStartup(process)
            verifyContract("http://127.0.0.1:$internal")
            for (path in listOf(
                "/api/v1/contests/practice/status",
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
            assertEquals(1, process.exitValue(), logs)
            assertContains(logs, "database_startup_failed")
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
                        if (stored == null) stored = generation
                        assertEquals(stored, generation)
                        val id = generation.id
                        assertEquals(Generation(id, GenerationState.STAGED, through), client.generation("practice", id))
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
                        assertEquals(404, status(internal, "/api/v1/contests/practice/submissions"))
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

    private fun runApi(command: String, verify: (Process) -> Unit) {
        val executable = Path.of(System.getProperty("api.home"), "bin", "api")
        val builder = ProcessBuilder(executable.toString(), command, "--config", directory.toString())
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
