package org.icpclive.autoanalyst.katalyzer

import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import org.icpclive.autoanalyst.client.AutoAnalystClient
import org.icpclive.autoanalyst.model.v1.ContestMetadata
import org.icpclive.autoanalyst.model.v1.PenaltyRounding
import org.icpclive.autoanalyst.model.v1.Phase
import org.icpclive.autoanalyst.model.v1.Scoring
import org.icpclive.autoanalyst.model.v1.WorkerFrame
import org.icpclive.autoanalyst.model.v1.WorkerHeartbeat
import org.icpclive.autoanalyst.model.v1.WorkerRegistration
import org.icpclive.autoanalyst.model.v1.WorkerSession
import java.net.InetSocketAddress
import java.util.concurrent.ConcurrentLinkedQueue
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.time.Instant

class WorkerTest {
    @Test
    fun interruptedReplayResumesAndNewGenerationStartsAtZero() {
        val worker = WorkerRegistration("main", "launch", true, emptyList())
        val session = Json.encodeToString(WorkerSession("session", "main", true, emptyList(), Instant.fromEpochSeconds(0), null, 0))
        val metadata = ContestMetadata(
            "practice", Phase.Before(null, null), Scoring.ICPC, 18000000, null,
            emptyList(), emptyList(), emptyList(), emptyList(), emptyList(),
            PenaltyRounding.EACH_SUBMISSION_DOWN_TO_MINUTE, 1200000, true, null, 1.0, false,
        )
        val update = Json.encodeToString<WorkerFrame>(WorkerFrame.Update(1, metadata)) + "\n"
        val complete = Json.encodeToString<WorkerFrame>(WorkerFrame.SyncComplete(1)) + "\n"
        val registrations = ConcurrentLinkedQueue<String>()
        val feeds = ConcurrentLinkedQueue<String>()
        val observed = CompletableDeferred<Unit>()
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        var generation = 1
        server.createContext("/api/v1/contests/practice/") { exchange ->
            val path = exchange.requestURI.path.substringAfter("/practice/")
            val body = exchange.requestBody.bufferedReader().readText()
            var status = 200
            var type = "application/json"
            val response = when (path) {
                "workers" -> {
                    registrations.add(body)
                    if (registrations.size == 1) status = 503
                    session
                }

                "workers/main/heartbeat" -> {
                    val heartbeat = Json.decodeFromString<WorkerHeartbeat>(body)
                    if (heartbeat.generationId == 2L && heartbeat.receivedThrough == 1L) observed.complete(Unit)
                    session
                }

                "workers/main/release" -> session

                "generations" -> """[{"id":$generation,"state":"staged","throughSequence":1}]"""

                else -> {
                    feeds.add("$path?${exchange.requestURI.query}")
                    type = "application/x-ndjson"
                    when (feeds.size) {
                        1 -> update

                        // EOF before the marker.
                        2 -> {
                            generation = 2
                            complete
                        }

                        else -> update + complete
                    }
                }
            }.toByteArray()
            exchange.responseHeaders.set("Content-Type", type)
            exchange.sendResponseHeaders(status, response.size.toLong())
            exchange.responseBody.use { it.write(response) }
        }
        server.start()
        try {
            AutoAnalystClient("http://127.0.0.1:${server.address.port}").use { client ->
                runBlocking {
                    val job = launch { Worker(client, "practice", worker).run() }
                    withTimeout(10_000) { observed.await() }
                    job.cancelAndJoin()
                }
            }
            assertEquals(List(2) { Json.encodeToString(worker) }, registrations.toList())
            assertEquals(
                listOf("generations/1/event-feed?after=0", "generations/1/event-feed?after=1", "generations/2/event-feed?after=0"),
                feeds.toList(),
            )
        } finally {
            server.stop(0)
        }
    }
}
