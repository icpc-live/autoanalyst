package org.icpclive.autoanalyst.api

import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.icpclive.autoanalyst.client.AutoAnalystClient
import org.icpclive.autoanalyst.model.v1.SourceStatus
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.io.TempDir
import java.net.HttpURLConnection
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.URI
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.FileTime
import java.time.Instant
import java.util.concurrent.TimeUnit
import kotlin.io.path.copyTo
import kotlin.io.path.createDirectories
import kotlin.io.path.readText
import kotlin.io.path.writeText
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.TimeSource

@Tag("integration")
@Tag("rehearsal")
class ContestRehearsalTest {
    @TempDir
    lateinit var root: Path
    private val repo = Path.of(System.getProperty("release.root"))
    private val previous = System.getProperty("previous.katalyzer")?.let { Path.of(it) }
    private val site get() = root.resolve("site")
    private val config get() = site.resolve("config")
    private val app get() = root.resolve("app")
    private val history get() = site.resolve("backups.git")
    private val incoming get() = site.resolve("incoming/team2/A.cpp")
    private val services = linkedMapOf<String, Process>()
    private val contest = "practice"

    private fun builder(vararg args: String) = ProcessBuilder(*args).directory(root.toFile()).redirectErrorStream(true).apply {
        environment()["JAVA_HOME"] = System.getProperty("java.home")
        environment()["GIT_CONFIG_GLOBAL"] = "/dev/null"
        environment()["GIT_CONFIG_NOSYSTEM"] = "1"
    }

    private fun command(vararg args: String, env: Map<String, String> = emptyMap()): String {
        val log = root.resolve("command.log")
        val child = builder(*args).apply { environment().putAll(env) }.redirectOutput(log.toFile()).start()
        try {
            check(child.waitFor(120, TimeUnit.SECONDS) && child.exitValue() == 0) { "${args.first()} failed\n${log.readText()}" }
            return log.readText().trim()
        } finally {
            if (child.isAlive) {
                child.descendants().forEach { it.destroyForcibly() }
                child.destroyForcibly().waitFor()
            }
        }
    }

    private fun git(dir: Path, vararg args: String) = command("git", "-C", dir.toString(), *args)

    private fun configure(db: TestDatabase, upstream: ClicsFixture, internal: Int, external: Int) {
        // Package in a disposable clone so neither release archives nor refs in the
        // operator's checkout can be overwritten by this practice configuration.
        check(git(repo, "status", "--porcelain").isEmpty()) { "Commit changes before the rehearsal" }
        command("git", "clone", "-q", "--local", "--no-hardlinks", repo.toString(), app.toString())
        assertEquals(git(repo, "rev-parse", "HEAD"), git(app, "rev-parse", "HEAD"))
        for (part in listOf("api", "katalyzer", "code-analyzer", "icat")) {
            val path = "$part/build/distributions/$part.zip"
            app.resolve(path).parent.createDirectories()
            repo.resolve(path).copyTo(app.resolve(path))
        }
        config.resolve("workers").createDirectories()
        for (worker in listOf("main", "sources")) {
            app.resolve("examples/config/workers/$worker.yaml").copyTo(config.resolve("workers/$worker.yaml"))
        }
        config.resolve("common.yaml").writeText("contestId: practice\napiUrl: http://127.0.0.1:$internal\ntimeZone: UTC\n")
        config.resolve("api.yaml").writeText(
            """
            internal: {port: $internal}
            external: {port: $external}
            shutdownGracePeriod: 5s
            requiredWorkers: [main]
            database: {name: ${db.name}, port: ${db.port}, user: postgres, passwordFile: ../password}
            ingestion: {settingsFile: settings.json}
            sources: {enabled: true, concurrency: 2}
            synchronization: {initialDataTimeout: 6s, workerHeartbeatTimeout: 3s, consistencyCheckInterval: 5s}
            icatDirectory: ../web
            """.trimIndent(),
        )
        site.resolve("password").writeText("test")
        config.resolve("settings.json").writeText("""{"type":"clics","feeds":[{"source":"${upstream.url}","contestId":"practice"}]}""")
        config.resolve("code-analyzer").createDirectories().resolve("analyzer.yaml").writeText(
            """
            source: team-backups
            repository: ../../backups.git
            localDirectory: ../../incoming
            interval: 1s
            extensions: {cpp: cpp}
            """.trimIndent(),
        )
        incoming.parent.createDirectories()
        git(config, "init", "-q")
    }

    private fun commitConfig(message: String) {
        git(config, "add", ".")
        git(config, "-c", "user.name=Rehearsal", "-c", "user.email=test@example.org", "commit", "-qm", message)
    }

    private fun manifest(bundle: Path) = Json.parseToJsonElement(bundle.resolve("release.json").readText()).jsonObject

    private fun pack(part: String): JsonObject {
        val bundle = root.resolve(part)
        println(command("python3", "-B", app.resolve("deploy/package.py").toString(), part, config.toString()))
        command("unzip", "-q", app.resolve("build/releases/autoanalyst-$part.zip").toString(), "-d", bundle.toString())
        val release = manifest(bundle)
        assertEquals(git(config, "rev-parse", "HEAD"), release.getValue("configuration").jsonPrimitive.content)
        assertEquals(git(app, "rev-parse", "HEAD"), release.getValue("application").jsonPrimitive.content)
        println(release)
        return release
    }

    private fun deploy(part: String, action: String, vararg names: String) {
        val bundle = root.resolve(part)
        command("python3", bundle.resolve("deploy.py").toString(), action, *names, "--root", site.toString(), "--native")
    }

    private fun install() {
        commitConfig("Configure single-host rehearsal")
        val release = pack("bundle")
        if (previous == null) {
            deploy("bundle", "install", "icat", "api", "main", "sources", "code-analyzer")
            return
        }
        // Repackage the trusted previous worker against this exact practice
        // configuration. Only the disposable clone changes revisions.
        val old = manifest(previous)
        val revision = old.getValue("application").jsonPrimitive.content
        require(revision.matches(Regex("[0-9a-f]{40}")))
        val hash = old.getValue("components").jsonObject.getValue("katalyzer")
        require(hash != release.getValue("components").jsonObject.getValue("katalyzer"))
        git(app, "checkout", "--detach", "-q", revision)
        previous.resolve("katalyzer.zip").copyTo(app.resolve("katalyzer/build/distributions/katalyzer.zip"), overwrite = true)
        val repacked = pack("katalyzer")
        assertEquals(hash, repacked.getValue("components").jsonObject.getValue("katalyzer"))
        assertEquals(old["liveV3"], repacked["liveV3"])
        deploy("bundle", "install", "icat", "api", "sources", "code-analyzer")
        deploy("katalyzer", "install", "main")
    }

    private fun updateMain() {
        if (previous == null) {
            val worker = config.resolve("workers/main.yaml")
            worker.writeText(worker.readText().replace("scoreboardMinInterval: 2s", "scoreboardMinInterval: 500ms"))
            commitConfig("Reduce scoreboard publication delay")
            pack("katalyzer")
            deploy("katalyzer", "update", "main")
        } else {
            deploy("bundle", "update", "main")
        }
        val current = manifest(site.resolve("applications/main/current"))
        assertEquals(git(repo, "rev-parse", "HEAD"), current.getValue("application").jsonPrimitive.content)
        assertEquals(git(config, "rev-parse", "HEAD"), current.getValue("configuration").jsonPrimitive.content)
    }

    private fun log(name: String) = root.resolve("$name.log")

    private fun start(name: String, vararg flags: String): Process {
        check(name !in services)
        val worker = name == "main" || name == "sources"
        val part = if (worker) "katalyzer" else name
        val args = if (worker) arrayOf("--worker", name) else emptyArray()
        return builder(site.resolve("applications/$name/current/bin/$part").toString(), "serve", "--config", config.toString(), *args, *flags)
            .redirectOutput(ProcessBuilder.Redirect.appendTo(log(name).toFile())).start().also { services[name] = it }
    }

    private fun stop(name: String) {
        val process = services.remove(name) ?: return
        process.destroy()
        if (!process.waitFor(15, TimeUnit.SECONDS)) {
            process.destroyForcibly().waitFor()
            error("$name did not shut down")
        }
    }

    private suspend fun await(label: String, condition: suspend () -> Boolean) {
        val start = TimeSource.Monotonic.markNow()
        withTimeout(35_000) {
            while (true) {
                for ((name, process) in services) check(process.isAlive) { "$name exited unexpectedly" }
                if (condition()) break
                delay(100)
            }
        }
        println("$label in ${start.elapsedNow().inWholeMilliseconds} ms")
    }

    private fun response(url: String): Int = try {
        val request = URI(url).toURL().openConnection() as HttpURLConnection
        request.connectTimeout = 1000
        request.readTimeout = 3000
        try {
            request.responseCode
        } finally {
            request.disconnect()
        }
    } catch (_: java.io.IOException) {
        -1
    }

    private fun capture(minute: Int) {
        val file = site.resolve("edit.tmp")
        file.writeText("int main() {\n  int x = $minute;\n  x++;\n  x++;\n  return x;\n}\n")
        Files.setLastModifiedTime(file, FileTime.from(Instant.parse("2024-04-18T10:0$minute:00Z")))
        Files.move(file, incoming, java.nio.file.StandardCopyOption.REPLACE_EXISTING)
    }

    private fun sourceEvents(upstream: ClicsFixture): List<String> {
        upstream.serveArchives { exchange ->
            exchange.use {
                val value = if (it.requestURI.path.endsWith("101")) 1 else 0
                val bytes = sourceZip("A.cpp" to "int main() { return $value; }".toByteArray())
                it.sendResponseHeaders(200, bytes.size.toLong())
                it.responseBody.write(bytes)
            }
        }
        return upstream.lines.map { line ->
            val event = Json.parseToJsonElement(line).jsonObject
            val id = event["id"]?.jsonPrimitive?.content
            if (id !in setOf("101", "103")) {
                line
            } else {
                val url = upstream.url.removeSuffix("/api") + "/archives/$id"
                line.replace("\"language_id\"", """"files":[{"href":"$url","mime":"application/zip"}],"language_id"""")
            }
        }
    }

    private fun socket() = ServerSocket().apply { bind(InetSocketAddress("127.0.0.1", 0)) }

    @Test
    fun committedReleaseOnOneHost() = runBlocking {
        val db = TestDatabase(empty = true)
        val (internal, external) = socket().use { a -> socket().use { b -> a.localPort to b.localPort } }
        val base = "http://127.0.0.1:$internal"
        val broadcast = "http://127.0.0.1:$external"
        ClicsFixture().use { upstream ->
            configure(db, upstream, internal, external)
            install()
            val lines = sourceEvents(upstream)
            upstream.rest = lines.dropLast(1)
            try {
                // REST works but the feed is silent. The operator must investigate.
                val failed = start("api")
                check(failed.waitFor(20, TimeUnit.SECONDS))
                assertEquals(4, failed.exitValue())
                assertTrue("synchronization_timeout" in log("api").readText() && "initial_data" in log("api").readText())
                check(upstream.firstFeedClosed.await(5, TimeUnit.SECONDS))
                stop("api")
                println("Silent feed stopped with exit 4, restoring upstream")
                upstream.feed.addAll(upstream.rest)
                start("api")
                start("main")
                start("sources")
                start("code-analyzer")
                await("Initial activation") { response("$base/health/ready") == 200 }
                assertEquals(404, response("$broadcast/api/v1/contests/practice/status"))
                assertEquals(404, response("$broadcast/api/contests/contest/submissions/101/files/0"))
                val reader = BroadcastChecks(external, root)
                AutoAnalystClient(base).use { client ->
                    val active = checkNotNull(client.contestStatus(contest).activeGenerationId)
                    suspend fun sessions() = client.workers(contest).sessions.associateBy { it.workerId }
                    suspend fun caughtUp() = sessions().let { workers ->
                        workers.keys == setOf("main", "sources") && workers.values.all { it.progress?.lag == 0L && !it.heartbeatOverdue }
                    }
                    await("Source analysis") { caughtUp() && client.commentary(contest).any { it.ruleId == "SmallFixAfterAccepted" } }
                    assertEquals(SourceStatus.AVAILABLE, client.submissionFiles(contest, "103").status)
                    val owners = sessions()
                    check(services.remove("main")!!.destroyForcibly().waitFor(5, TimeUnit.SECONDS))
                    upstream.rest = lines
                    upstream.feed.add(lines.last())
                    await("Overdue main and uncommitted live input") {
                        val main = sessions().getValue("main")
                        main.heartbeatOverdue && (main.progress?.lag ?: 0) > 0
                    }
                    updateMain()
                    start("main", "--replace-session", owners.getValue("main").sessionId)
                    await("Replacement processes live finish") { caughtUp() && client.commentary(contest).size == REFERENCE_COMMENTARY_COUNT + 1 }
                    assertEquals(owners.getValue("sources").sessionId, sessions().getValue("sources").sessionId)
                    assertEquals(active, client.contestStatus(contest).activeGenerationId)

                    capture(5)
                    await("Git capture and problem inference") {
                        val item = client.edits(contest).items.singleOrNull()?.observation
                        item?.attribution?.problemId == "bridges" && item.edit.linesAdded == 6
                    }
                    println(
                        command(
                            "sh",
                            repo.resolve("icat/node.sh").toString(),
                            "run",
                            "browser",
                            "--",
                            "contest.spec.ts",
                            "--output=build/playwright/rehearsal",
                            env = mapOf("ICAT_API" to base, "BROADCAST_API" to "$broadcast/api/contests/contest", "AA_CONTEST_REHEARSAL" to "1"),
                        ),
                    )
                    val entries = client.commentary(contest)
                    val standings = client.activeScoreboard(contest).rows
                    val note = entries.single { it.ruleId == null }
                    assertEquals(5L, note.revision)
                    val journal = reader.replay()
                    assertEquals(14, journal.size)
                    assertEquals(journal.size, journal.map { it["token"] }.distinct().size)
                    val token = journal[8].getValue("token").jsonPrimitive.content
                    val first = git(history, "rev-parse", "refs/analyzer/ack")
                    stop("main")
                    stop("sources")
                    stop("api")
                    capture(6)
                    await("Offline Git capture") { git(history, "rev-parse", "HEAD") != first }
                    assertEquals(first, git(history, "rev-parse", "refs/analyzer/ack"))
                    upstream.feed.addAll(lines)
                    start("api", "--rebuild-contest")
                    start("main")
                    start("sources")
                    await("Replacement activation") { response("$base/health/ready") == 200 }
                    await("Workers and collector caught up") {
                        caughtUp() && client.edits(contest).items.size == 2 && git(history, "rev-parse", "HEAD") == git(history, "rev-parse", "refs/analyzer/ack")
                    }
                    val replacement = checkNotNull(client.contestStatus(contest).activeGenerationId)
                    assertTrue(replacement > active)
                    assertEquals(standings, client.activeScoreboard(contest).rows)
                    val edits = client.edits(contest).items.map { checkNotNull(it.observation) }
                    assertEquals(setOf(first, git(history, "rev-parse", "HEAD")), edits.map { it.batchId }.toSet())
                    assertTrue(edits.all { it.attribution?.problemId == "bridges" })
                    assertEquals(entries.map { it.id to it.enteredFeedAt }, client.commentary(contest).map { it.id to it.enteredFeedAt })
                    assertEquals(note, client.commentaryItem(contest, note.id))
                    assertEquals(journal, reader.replay())
                    assertEquals(journal.drop(9), reader.replay(token))
                    println("Generations $active -> $replacement, edits 2, broadcast prefix ${journal.size}, resumed 5 revisions, no duplicate announcements")
                }
            } catch (failure: Throwable) {
                for (name in listOf("api", "main", "sources", "code-analyzer")) println(log(name).toFile().takeIf { it.exists() }?.readText()?.takeLast(1400))
                throw failure
            } finally {
                for (name in services.keys.toList().asReversed().sortedBy { it == "api" }) stop(name)
            }
        }
    }
}
