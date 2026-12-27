package org.icpclive.autoanalyst.client

import com.sun.net.httpserver.HttpServer
import io.ktor.serialization.JsonConvertException
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.SerializationException
import org.icpclive.autoanalyst.model.ContestStatus
import java.net.InetSocketAddress
import java.net.URI
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class AutoAnalystClientTest {
    @Test
    fun encodesOpaqueIdsAndRetriesTransientFailures() {
        val id = "final /#?+%"
        val paths = ConcurrentLinkedQueue<String>()
        withServer({ path ->
            paths.add(path)
            if (paths.size == 1) {
                503 to "{}"
            } else {
                200 to """{"contestId":"$id","databaseAvailable":true,"future":1}"""
            }
        }) { client ->
            assertEquals(ContestStatus(id, true), client.contestStatus(id))
            assertEquals(2, paths.size)
            for (path in paths) {
                val segments = path.split('/').map { URI(it).path }
                assertEquals(listOf("", "prefix", "api", "v1", "contests", id, "status"), segments)
            }
        }
    }

    @Test
    fun malformedSuccessIsNotRetried() {
        val requests = AtomicInteger()
        withServer({
            requests.incrementAndGet()
            200 to """{"contestId":"practice"}"""
        }) { client ->
            assertFailsWith<JsonConvertException> { client.contestStatus("practice") }
            assertEquals(1, requests.get())
        }
    }

    @Test
    fun rejectsMalformedTruncatedAndDiscontinuousWorkerStreams() {
        val marker = """{"type":"sync-complete","throughSequence":0}"""
        val requests = AtomicInteger()
        val bodies = listOf("", marker, "$marker\n$marker", "{")
        withServer({ bodies[requests.getAndIncrement()].let { 200 to it } }, "application/x-ndjson") { client ->
            assertFailsWith<IllegalStateException> { client.eventFeed("c", 1).toList() }
            assertFailsWith<IllegalStateException> { client.eventFeed("c", 1, after = 1).toList() }
            assertFailsWith<IllegalStateException> { client.eventFeed("c", 1).toList() }
            assertFailsWith<SerializationException> { client.eventFeed("c", 1).toList() }
            assertEquals(bodies.size, requests.get())
        }
    }

    private fun withServer(
        reply: (String) -> Pair<Int, String>,
        contentType: String = "application/json",
        test: suspend (AutoAnalystClient) -> Unit,
    ) {
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/") { exchange ->
            val (status, body) = reply(exchange.requestURI.rawPath)
            val bytes = body.toByteArray()
            exchange.responseHeaders.add("Content-Type", contentType)
            exchange.sendResponseHeaders(status, bytes.size.toLong())
            exchange.responseBody.use { it.write(bytes) }
        }
        server.start()
        try {
            AutoAnalystClient("http://127.0.0.1:${server.address.port}/prefix/").use { client ->
                runBlocking { test(client) }
            }
        } finally {
            server.stop(0)
        }
    }
}
