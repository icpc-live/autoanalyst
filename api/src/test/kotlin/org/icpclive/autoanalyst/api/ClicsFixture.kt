package org.icpclive.autoanalyst.api

import com.sun.net.httpserver.HttpHandler
import com.sun.net.httpserver.HttpServer
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.net.InetSocketAddress
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

internal class ClicsFixture : AutoCloseable {
    val lines = requireNotNull(javaClass.getResource("/contest.ndjson")).readText().trim().lines()
    val requests = AtomicInteger()
    val firstFeedClosed = CountDownLatch(1)
    val connections = AtomicInteger()
    val feed = LinkedBlockingQueue<String>()

    fun serveArchives(handler: HttpHandler) {
        server.createContext("/archives/", handler)
    }

    fun disconnect() {
        feed.add("disconnect")
    }

    @Volatile var rest = lines

    @Volatile var fail = false
    private val workers = Executors.newCachedThreadPool()
    private val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
    val url = "http://127.0.0.1:${server.address.port}/api"

    init {
        server.executor = workers
        val path = "/api/contests/practice"
        server.createContext(path) { exchange ->
            exchange.use {
                val resource = it.requestURI.path.removePrefix(path).removePrefix("/").ifEmpty { "contest" }
                if (resource == "event-feed") {
                    connections.incrementAndGet()
                    it.responseHeaders.add("Content-Type", "application/x-ndjson")
                    it.sendResponseHeaders(200, 0)
                    try {
                        while (true) {
                            val line = feed.poll(200, TimeUnit.MILLISECONDS).orEmpty()
                            if (line == "disconnect") return@createContext
                            it.responseBody.write("$line\n".toByteArray())
                            it.responseBody.flush()
                        }
                    } finally {
                        firstFeedClosed.countDown()
                    }
                }
                if (resource == "contest") requests.incrementAndGet()
                if (fail) {
                    it.sendResponseHeaders(503, -1)
                    return@use
                }
                val data = rest.map { line -> Json.parseToJsonElement(line).jsonObject }
                    .filter { event -> event.getValue("type").jsonPrimitive.content == resource }
                    .map { event -> event.getValue("data") }
                val body = if (resource in listOf("contest", "state")) data.last() else JsonArray(data)
                val bytes = body.toString().toByteArray()
                it.responseHeaders.add("Content-Type", "application/json")
                it.sendResponseHeaders(200, bytes.size.toLong())
                it.responseBody.write(bytes)
            }
        }
        server.start()
    }

    override fun close() {
        server.stop(0)
        workers.shutdownNow()
    }
}
