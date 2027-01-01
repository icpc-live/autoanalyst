package org.icpclive.autoanalyst.api

import com.sun.net.httpserver.HttpServer
import java.net.InetSocketAddress
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.FileTime
import java.time.Instant
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.io.path.createDirectories
import kotlin.io.path.readText
import kotlin.io.path.writeText
import kotlin.test.assertEquals
import kotlin.test.assertTrue

internal class CollectorFixture(private val root: Path, private val port: Int) {
    private val team = root.resolve("incoming/team2").createDirectories()
    private val common = root.resolve("common.yaml")
    private val executable = Path.of(System.getProperty("analyzer.home"), "bin", "code-analyzer")

    init {
        root.resolve("code-analyzer").createDirectories().resolve("analyzer.yaml").writeText(
            """
 source: practice
 repository: ../archive.git
 localDirectory: ../incoming
 extensions: {cpp: cpp}
 keywords: {bridges: [bridge]}
 teamDecorations:
   "2": [fox]
            """.trimIndent(),
        )
    }
    fun capture(minute: Int, contents: String) {
        val file = team.resolve("foxA.cpp")
        file.writeText(contents)
        Files.setLastModifiedTime(file, FileTime.from(Instant.parse("2024-04-18T10:0$minute:00Z")))
        run("capture")
    }

    fun run(command: String, success: Boolean = true, extra: List<String> = emptyList()) {
        val log = root.resolve("analyzer.log")
        val builder = ProcessBuilder(listOf(executable.toString(), command, "--config", root.toString()) + extra)
        builder.environment()["JAVA_HOME"] = System.getProperty("java.home")
        val process = builder.redirectErrorStream(true).redirectOutput(log.toFile()).start()
        try {
            if (command == "serve") {
                val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(15)
                while ("capture_complete" !in log.readText() && process.isAlive && System.nanoTime() < deadline) Thread.sleep(50)
                assertTrue("\"pendingBatches\":1" in log.readText().replace(" ", ""), log.readText())
                process.destroy()
                assertTrue(process.waitFor(10, TimeUnit.SECONDS), log.readText())
                assertTrue("shutdown_complete" in log.readText(), log.readText())
                return
            }
            assertTrue(process.waitFor(40, TimeUnit.SECONDS), log.readText())
            assertEquals(success, process.exitValue() == 0, log.readText())
        } finally {
            if (process.isAlive) process.destroyForcibly().waitFor()
        }
    }

    fun ignore() {
        val command = root.resolve("ignore.yaml")
        command.writeText(
            """
 requestId: operator
 decision:
   teamId: "2"
   path: foxA.cpp
   action: IGNORE
   author: Ada
   fromMs: 300000
   untilMs: 360000
            """.trimIndent(),
        )
        repeat(2) { run("map", extra = listOf(command.toString())) }
    }

    // Forward a real write, then lose only its successful acknowledgement.
    fun loseReceipt() {
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        val original = common.readText()
        val statuses = java.util.concurrent.ConcurrentLinkedQueue<String>()
        val lost = AtomicBoolean()
        HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).build().use { http ->
            server.createContext("/") { exchange ->
                val uri = URI("http://127.0.0.1:$port${exchange.requestURI}")
                val request = HttpRequest.newBuilder(uri).header("Content-Type", "application/json")
                    .method(exchange.requestMethod, HttpRequest.BodyPublishers.ofByteArray(exchange.requestBody.readBytes())).build()
                val response = http.send(request, HttpResponse.BodyHandlers.ofByteArray())
                statuses.add("${uri.path} ${response.statusCode()}")
                if ("/edit-batches/" in uri.path && response.statusCode() == 200) {
                    lost.set(true)
                    exchange.sendResponseHeaders(503, -1)
                    exchange.close()
                } else {
                    exchange.responseHeaders.set("Content-Type", "application/json")
                    exchange.sendResponseHeaders(response.statusCode(), response.body().size.toLong())
                    exchange.responseBody.use { it.write(response.body()) }
                }
            }
            server.start()
            try {
                common.writeText(original.replace(":$port", ":${server.address.port}"))
                run("drain", success = false)
                assertTrue(lost.get(), "$statuses: " + root.resolve("analyzer.log").readText())
            } finally {
                common.writeText(original)
                server.stop(0)
            }
        }
    }
}
