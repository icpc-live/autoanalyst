package org.icpclive.autoanalyst.katalyzer

import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import org.icpclive.autoanalyst.adapter.withContestState
import org.icpclive.autoanalyst.client.AutoAnalystClient
import org.icpclive.autoanalyst.model.v1.AnalysisWrite
import org.icpclive.autoanalyst.model.v1.CheckpointWrite
import org.icpclive.autoanalyst.model.v1.ContestMetadata
import org.icpclive.autoanalyst.model.v1.PenaltyRounding
import org.icpclive.autoanalyst.model.v1.Phase
import org.icpclive.autoanalyst.model.v1.ResultRef
import org.icpclive.autoanalyst.model.v1.RuleCompletion
import org.icpclive.autoanalyst.model.v1.Scoreboard
import org.icpclive.autoanalyst.model.v1.ScoreboardReceipt
import org.icpclive.autoanalyst.model.v1.ScoreboardWrite
import org.icpclive.autoanalyst.model.v1.Scoring
import org.icpclive.autoanalyst.model.v1.SequenceRange
import org.icpclive.autoanalyst.model.v1.WorkerFrame
import org.icpclive.autoanalyst.model.v1.WorkerHeartbeat
import org.icpclive.autoanalyst.model.v1.WorkerProgress
import org.icpclive.autoanalyst.model.v1.WorkerRegistration
import org.icpclive.autoanalyst.model.v1.WorkerRelease
import org.icpclive.autoanalyst.model.v1.WorkerSession
import java.net.InetSocketAddress
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.zip.GZIPInputStream
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant

class WorkerTest {
    private val metadata = ContestMetadata(
        "practice", Phase.Before(null, null), Scoring.ICPC, 18000000, null,
        emptyList(), emptyList(), emptyList(), emptyList(), emptyList(),
        PenaltyRounding.EACH_SUBMISSION_DOWN_TO_MINUTE, 1200000, true, null, 1.0, false,
    )

    @Test
    fun coalescesBurstsAndAcceleratedMinutesAndStillRefreshesAfterStop() = runBlocking {
        val sent = mutableListOf<Scoreboard>()
        val publisher = ScoreboardPublisher(3, 7, 2_000) { sent.add(it) }
        val start = Instant.fromEpochSeconds(0)
        withContestState { apply ->
            val running = apply(metadata.copy(phase = Phase.Running(start, null, false), emulationSpeed = 60.0))
            suspend fun refresh(seq: Long, seconds: Int) = publisher.refresh(ScoreboardInput(seq, running), start + seconds.seconds, seconds * 1000L)
            refresh(10, 0)
            refresh(11, 1)
            refresh(12, 1)
            refresh(13, 2)
            refresh(13, 5)
            assertEquals(listOf(10L, 13L, 13L), sent.map { it.throughSequence })
            assertEquals(listOf(0L, 120_000L, 300_000L), sent.map { it.contestTimeMs })
            val stopped = apply(metadata.copy(phase = Phase.Over(start, start + 300.seconds, null)))
            publisher.refresh(ScoreboardInput(14, stopped), start + 300.seconds, 300_000)
            publisher.refresh(ScoreboardInput(14, stopped), start + 400.seconds, 400_000)
            assertEquals(4, sent.size)
            publisher.refresh(ScoreboardInput(15, stopped), start + 401.seconds, 401_000)
            assertEquals((8L..12L).toList(), sent.map { it.revision })
            assertEquals(15L, sent.last().throughSequence)
            assertEquals(metadata.durationMs, sent.last().contestTimeMs)
        }
    }

    @Test
    fun shutdownDuringRegistrationReleasesTheAcceptedSession() = runBlocking {
        val registration = WorkerRegistration("main", "launch", true, emptyList())
        val session = WorkerSession("accepted", "main", true, emptyList(), Instant.fromEpochSeconds(0), null, 0)
        val requests = ConcurrentLinkedQueue<String>()
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        try {
            AutoAnalystClient("http://127.0.0.1:${server.address.port}").use { client ->
                withTimeout(10_000) {
                    val job = launch(start = CoroutineStart.LAZY) { Worker(client, "practice", registration, 2_000).run() }
                    server.createContext("/api/v1/contests/practice/") { exchange ->
                        val path = exchange.requestURI.path.substringAfter("/practice/")
                        val body = exchange.requestBody.bufferedReader().readText()
                        requests.add("$path $body")
                        // The API has committed the session, but the worker has not received its ID yet.
                        if (path == "workers") job.cancel()
                        val response = Json.encodeToString(session).toByteArray()
                        exchange.responseHeaders.set("Content-Type", "application/json")
                        exchange.sendResponseHeaders(200, response.size.toLong())
                        exchange.responseBody.use { it.write(response) }
                    }
                    server.start()
                    job.join()
                }
            }
            assertEquals(
                listOf("workers ${Json.encodeToString(registration)}", "workers/main/release ${Json.encodeToString(WorkerRelease(session.sessionId))}"),
                requests.toList(),
            )
        } finally {
            server.stop(0)
        }
    }

    @Test
    fun interruptedReplayResumesAndNewGenerationStartsAtZero() {
        val predictor = RuleConfig("RankPredictor", "v1").configure("rules")
        val worker = WorkerRegistration("main", "launch", true, listOf(predictor.assignment))
        val session = Json.encodeToString(WorkerSession("session", "main", true, worker.rules, Instant.fromEpochSeconds(0), null, 0))
        val update = Json.encodeToString<WorkerFrame>(WorkerFrame.Update(1, fixture("contest"))) + "\n"
        val outcomes = ConcurrentLinkedQueue<AnalysisWrite>()
        val complete = Json.encodeToString<WorkerFrame>(WorkerFrame.SyncComplete(1)) + "\n"
        val registrations = ConcurrentLinkedQueue<String>()
        val feeds = ConcurrentLinkedQueue<String>()
        val observed = CompletableDeferred<Unit>()
        val writes = ConcurrentLinkedQueue<ScoreboardWrite>()
        val checkpoints = ConcurrentLinkedQueue<CheckpointWrite>()
        val accepted = CompletableDeferred<Unit>()
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        var generation = 1
        var head = 1
        server.createContext("/api/v1/contests/practice/") { exchange ->
            val path = exchange.requestURI.path.substringAfter("/practice/")
            val stream = if (exchange.requestHeaders.getFirst("Content-Encoding") == "gzip") GZIPInputStream(exchange.requestBody) else exchange.requestBody
            val body = stream.bufferedReader().readText()
            var status = 200
            var type = "application/json"
            val response = when (path) {
                "generations/2/analysis" -> {
                    val request = Json.decodeFromString<AnalysisWrite>(body)
                    outcomes.add(request)
                    if (outcomes.size == 1) status = 503
                    Json.encodeToString(ResultRef(request.outcome.sequence, request.outcome.subject))
                }

                "generations/1/scoreboard", "generations/2/scoreboard" -> {
                    if (exchange.requestMethod == "GET") {
                        status = 404
                        """{"code":"scoreboard_unavailable","message":"No board"}"""
                    } else {
                        val request = Json.decodeFromString<ScoreboardWrite>(body)
                        writes.add(request)
                        if (writes.size == 1) status = 503
                        Json.encodeToString(ScoreboardReceipt(request.snapshot.revision, request.snapshot.throughSequence))
                    }
                }

                "generations/1/workers/main/checkpoint", "generations/2/workers/main/checkpoint" -> {
                    val request = Json.decodeFromString<CheckpointWrite>(body)
                    checkpoints.add(request)
                    val reply = WorkerProgress(generation.toLong(), head.toLong(), request.completed.throughSequence, 0, emptyList())
                    when (checkpoints.size) {
                        1 -> status = 503
                        2 -> generation = 2
                        3 -> head = 2
                        4 -> accepted.complete(Unit)
                    }
                    Json.encodeToString(reply)
                }

                "workers" -> {
                    if (exchange.requestMethod == "GET") {
                        """{"requiredWorkers":["main"],"sessions":[$session]}"""
                    } else {
                        registrations.add(body)
                        if (registrations.size == 1) status = 503
                        session
                    }
                }

                "workers/main/heartbeat" -> {
                    val heartbeat = Json.decodeFromString<WorkerHeartbeat>(body)
                    if (heartbeat.generationId == 2L && heartbeat.receivedThrough == 2L) observed.complete(Unit)
                    session
                }

                "workers/main/release" -> session

                "generations" -> """[{"id":$generation,"state":"${if (head == 1) "staged" else "active"}","throughSequence":$head,"boundarySequence":1}]"""

                else -> {
                    feeds.add("$path?${exchange.requestURI.query}")
                    type = "application/x-ndjson"
                    when (feeds.size) {
                        1 -> update

                        // EOF before the marker.
                        2 -> complete

                        3 -> update + complete

                        else -> {
                            val change = WorkerFrame.Update(2, fixture("run"))
                            Json.encodeToString<WorkerFrame>(change) + "\n" + Json.encodeToString<WorkerFrame>(WorkerFrame.SyncComplete(2)) + "\n"
                        }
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
                    val job = launch { Worker(client, "practice", worker, 2_000, listOf(predictor)).run() }
                    withTimeout(10_000) {
                        observed.await()
                        accepted.await()
                    }
                    job.cancelAndJoin()
                }
            }
            assertEquals(listOf(1L, 1L, 2L, 2L), writes.map { it.snapshot.generationId })
            assertEquals(writes.first(), writes.elementAt(1))
            assertEquals(checkpoints.first(), checkpoints.elementAt(1))
            assertEquals(2, outcomes.size)
            assertEquals(outcomes.first(), outcomes.last())
            assertEquals("submission:s-001", outcomes.first().outcome.candidates.single().logicalKey)
            assertEquals(listOf(RuleCompletion("RankPredictor", emptyList())), checkpoints.first().rules)
            assertEquals(listOf(RuleCompletion("RankPredictor", listOf(ResultRef(2, "submission:s-001")))), checkpoints.last().rules)
            assertEquals(listOf(1L, 1L, 1L, 2L).map { SequenceRange(it, it) }, checkpoints.map { it.completed })
            assertEquals(listOf(1L, 1L, 1L, 2L), writes.map { it.snapshot.revision })
            assertEquals(List(2) { Json.encodeToString(worker) }, registrations.toList())
            assertEquals(
                listOf("generations/1/event-feed?after=0", "generations/1/event-feed?after=1", "generations/2/event-feed?after=0", "generations/2/event-feed?after=1"),
                feeds.toList(),
            )
        } finally {
            server.stop(0)
        }
    }
}
