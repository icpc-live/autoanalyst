package org.icpclive.autoanalyst.api

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.decodeFromJsonElement
import kotlinx.serialization.json.encodeToJsonElement
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.icpclive.autoanalyst.client.ApiException
import org.icpclive.autoanalyst.client.AutoAnalystClient
import org.icpclive.autoanalyst.model.ApiError
import org.icpclive.autoanalyst.model.ContestStatus
import org.icpclive.autoanalyst.model.v1.AnalysisHistoryRequest
import org.icpclive.autoanalyst.model.v1.AnalysisOutcome
import org.icpclive.autoanalyst.model.v1.AnalysisWrite
import org.icpclive.autoanalyst.model.v1.CheckpointWrite
import org.icpclive.autoanalyst.model.v1.NoteWrite
import org.icpclive.autoanalyst.model.v1.ResultRef
import org.icpclive.autoanalyst.model.v1.RuleCompletion
import org.icpclive.autoanalyst.model.v1.Scoreboard
import org.icpclive.autoanalyst.model.v1.SequenceRange
import org.icpclive.autoanalyst.model.v1.WorkerDirectory
import org.icpclive.autoanalyst.model.v1.WorkerHeartbeat
import org.icpclive.autoanalyst.model.v1.WorkerProgress
import org.icpclive.autoanalyst.model.v1.WorkerRegistration
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Duration
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

internal fun fixture(name: String): JsonElement {
    val resource = requireNotNull(ContestStatus::class.java.getResource("/contracts/v1/$name.json"))
    return Json.parseToJsonElement(resource.readText())
}

private fun JsonElement.at(vararg keys: String) = keys.fold(this) { node, key -> node.jsonObject.getValue(key) }

internal suspend fun verifyActiveContract(client: AutoAnalystClient) {
    val state = client.contestState("practice")
    assertEquals(fixture("active-generation"), Json.encodeToJsonElement(state.generation))
    assertEquals(state.contest.teams, client.teams("practice"))
    assertEquals(setOf("1", "2"), state.contest.teams.map { it.id }.toSet())
    assertEquals(state.contest.problems, client.problems("practice"))
    assertEquals("bridges", state.contest.problems.single().id)
    val submissions = client.submissions("practice")
    assertEquals(listOf("101", "102", "103"), submissions.map { it.id })
    val revision = client.submissionHistory("practice", "102").single()
    assertEquals(3, revision.sequence)
    assertEquals(submissions[1], revision.submission)
    assertTrue(client.submissionHistory("practice", "missing").isEmpty())
    verifyScoreboardContract(client.activeScoreboard("practice"))
}

internal fun verifyScoreboardContract(board: Scoreboard) {
    val sample = fixture("scoreboard")
    val expected = Json.decodeFromJsonElement<Scoreboard>(sample)
    assertEquals(sample, Json.encodeToJsonElement(board.copy(generatedAt = expected.generatedAt)))
}

internal suspend fun verifyCommentaryContract(client: AutoAnalystClient) {
    val automatic = client.commentary("practice")
    assertEquals(3, automatic.size)
    val request = Json.decodeFromJsonElement<NoteWrite>(fixture("note-write"))
    assertEquals(fixture("note-write"), Json.encodeToJsonElement(request))
    val created = client.createNote("practice", request)
    assertEquals(fixture("note-content"), Json.encodeToJsonElement(created.content))
    assertEquals("Ada", created.author)
    assertTrue(created.enteredFeedAt != null)
    val id = created.id
    assertEquals(created, client.commentaryItem("practice", id))
    val edit = request.copy(requestId = "edit", expectedRevision = 1, note = checkNotNull(request.note).copy(message = "{team:2} solved #pA"))
    val updated = client.reviseNote("practice", id, edit)
    assertEquals("#t2 solved #pA", updated.content.analystMessage)
    assertEquals(2, updated.revision)
    assertEquals(created, client.createNote("practice", request))
    assertEquals(updated, client.reviseNote("practice", id, edit))
    assertEquals(409, assertFailsWith<ApiException> { client.createNote("practice", request.copy(author = "Ben")) }.status)
    assertEquals(409, assertFailsWith<ApiException> { client.reviseNote("practice", id, edit.copy(requestId = "stale")) }.status)
    assertEquals(409, assertFailsWith<ApiException> { client.reviseNote("practice", automatic.first().id, edit.copy(requestId = "auto")) }.status)
    assertEquals(404, assertFailsWith<ApiException> { client.commentaryItem("practice", 999) }.status)
    val withdrawal = client.reviseNote("practice", id, NoteWrite("withdraw", "Ada", null, 2))
    assertTrue(withdrawal.content.retracted)
    assertEquals(updated.content.submissionIds, withdrawal.content.submissionIds)
    assertEquals(automatic, client.commentary("practice"))
    assertEquals(automatic + withdrawal, client.commentary("practice", includeRetracted = true))
    val restored = client.reviseNote("practice", id, request.copy(requestId = "restore", expectedRevision = 3))
    val history = client.commentaryHistory("practice", id)
    assertEquals(listOf(created, updated, withdrawal, restored), history)
    assertTrue(history.all { it.id == id && it.enteredFeedAt == created.enteredFeedAt })
    assertEquals(created.content, restored.content)
    val invalid = request.copy(requestId = "bad", note = checkNotNull(request.note).copy(message = "Unknown #pX"))
    assertEquals(400, assertFailsWith<ApiException> { client.createNote("practice", invalid) }.status)
}

internal fun verifyRuleResults(db: TestDatabase, session: String) {
    val results = db.source.connection.use { connection ->
        connection.createStatement().use { statement ->
            statement.executeQuery("SELECT session_id, outcome FROM analysis_result WHERE contest_id = 'practice' AND generation_id = 1 ORDER BY sequence").use { rows ->
                buildList {
                    while (rows.next()) add(rows.getString(1) to Json.decodeFromString<AnalysisOutcome>(rows.getString(2)))
                }
            }
        }
    }
    val solves = results.filter { it.second.rule.ruleId == "ProblemFirstSolved" }
    assertEquals(listOf("submission:101", "submission:103"), solves.filter { it.second.candidates.isEmpty() }.map { it.second.subject })
    val first = solves.single { it.second.candidates.isNotEmpty() }
    assertEquals(session, first.first)
    assertEquals(fixture("first-solve"), Json.encodeToJsonElement(first.second))
    val ranking = results.map { it.second }.filter { it.rule.ruleId == "RankingChange" }
    assertEquals(listOf(2L, 3L, 4L), ranking.map { it.sequence })
    assertTrue(ranking.first().candidates.isEmpty())
    assertEquals(listOf("102", "103"), ranking.flatMap { it.candidates }.flatMap { it.submissionIds })
    assertEquals(6, results.size)
}

internal suspend fun verifyAnalysisContract(client: AutoAnalystClient) {
    val outcome = Json.decodeFromJsonElement<AnalysisWrite>(fixture("analysis-write"))
    val registration = WorkerRegistration(outcome.workerId, "manual", false, listOf(outcome.outcome.rule))
    val session = client.register("practice", registration)
    client.heartbeat("practice", session.workerId, WorkerHeartbeat(session.sessionId, 1, 5))
    val worker = client.workers("practice").sessions.single()
    val initial = WorkerProgress(1, 5, 0, 5, listOf(SequenceRange(1, 5)))
    assertEquals(initial, worker.progress)
    assertEquals(5, worker.receivedThrough)
    val checkpoint = Json.decodeFromJsonElement<CheckpointWrite>(fixture("checkpoint-write"))
    assertEquals(fixture("analysis-write"), Json.encodeToJsonElement(outcome))
    assertEquals(fixture("checkpoint-write"), Json.encodeToJsonElement(checkpoint))
    val submit = outcome.copy(sessionId = worker.sessionId)
    val finish = checkpoint.copy(sessionId = worker.sessionId)
    suspend fun complete(write: CheckpointWrite) = client.completeWork("practice", 1, worker.workerId, write)
    val missing = assertFailsWith<ApiException> { complete(finish) }
    assertEquals(409, missing.status)
    assertEquals("incomplete_work", missing.error?.code)
    repeat(2) {
        assertEquals(ResultRef(3, "submission:102"), client.submitAnalysis("practice", 1, submit))
        assertEquals(fixture("worker-progress"), Json.encodeToJsonElement(complete(finish)))
    }
    val status = client.workers("practice").sessions.single { it.workerId == worker.workerId }
    val history = client.analysisHistory("practice", 1, worker.workerId, AnalysisHistoryRequest(worker.sessionId, outcome.outcome.rule))
    assertEquals(fixture("analysis-history"), Json.encodeToJsonElement(history))
    assertEquals(fixture("worker-progress"), Json.encodeToJsonElement(checkNotNull(status.progress)))
    val noResults = finish.copy(completed = SequenceRange(1, 2), rules = listOf(RuleCompletion("sample", emptyList())))
    assertEquals(WorkerProgress(1, 5, 5, 0, emptyList()), complete(noResults))
    assertEquals(400, assertFailsWith<ApiException> { complete(finish.copy(completed = SequenceRange(3, 6))) }.status)
    assertEquals(409, assertFailsWith<ApiException> { client.submitAnalysis("practice", 1, outcome) }.status)
    assertEquals(409, assertFailsWith<ApiException> { complete(checkpoint) }.status)
    client.release("practice", worker.workerId, worker.sessionId)
}

internal fun verifyReplayContract(baseUrl: String) {
    val base = "$baseUrl/api/v1/contests/practice/generations"
    HttpClient.newHttpClient().use { http ->
        fun read(path: String): String {
            val request = HttpRequest.newBuilder(URI.create("$base$path")).timeout(Duration.ofSeconds(5)).build()
            val response = http.send(request, HttpResponse.BodyHandlers.ofString())
            assertEquals(200, response.statusCode())
            return response.body()
        }
        assertEquals(fixture("generation"), Json.parseToJsonElement(read("/1")))
        val malformed = HttpRequest.newBuilder(URI.create("$base/1/scoreboard"))
            .header("Content-Type", "application/json")
            .header("Content-Encoding", "gzip")
            .PUT(HttpRequest.BodyPublishers.ofString("invalid"))
            .build()
        assertEquals(400, http.send(malformed, HttpResponse.BodyHandlers.discarding()).statusCode())
        val stream = read("/1/event-feed")
        assertTrue(stream.endsWith("\n"))
        val frames = stream.trimEnd().lines().map(Json::parseToJsonElement)
        assertEquals(6, frames.size)
        assertEquals(fixture("worker-run"), frames[2])
        assertEquals(fixture("sync-complete"), frames.last())
    }
}

internal fun verifyContract(baseUrl: String) {
    val healthy = fixture("status")
    val unknown = fixture("unknown-contest")
    HttpClient.newHttpClient().use { http ->
        fun get(path: String, status: Int = 200): JsonElement {
            val request = HttpRequest.newBuilder(URI.create("$baseUrl/api/v1/$path"))
                .timeout(Duration.ofSeconds(5))
                .build()
            val response = http.send(request, HttpResponse.BodyHandlers.ofString())
            assertEquals(status, response.statusCode())
            assertTrue(response.headers().firstValue("Content-Type").orElse("").startsWith("application/json"))
            return Json.parseToJsonElement(response.body())
        }
        assertEquals(healthy, get("contests/practice/status"))
        assertEquals(unknown, get("contests/missing/status?contestId=practice", 404))

        val spec = get("openapi.json")
        val files = "/api/v1/contests/{contestId}/submissions/{id}/files"
        assertEquals("retrySubmissionFiles", spec.at("paths", "$files/retry", "post", "operationId").jsonPrimitive.content)
        assertTrue("application/zip" in spec.at("paths", "$files/{index}", "get", "responses", "200", "content").jsonObject)
        val analysis = spec.at("paths", "/api/v1/contests/{contestId}/analysis-feed", "get")
        assertEquals("followAnalysis", analysis.at("operationId").jsonPrimitive.content)
        val lines = analysis.at("responses", "200", "content", "application/x-ndjson", "schema")
        assertTrue("AnalysisFrame" in lines.toString(), lines.toString())
        val frames = spec.at("components", "schemas", "AnalysisFrame")
        assertTrue("sync-complete" in frames.toString(), frames.toString())
        assertTrue("generation-activated" in frames.toString(), frames.toString())
        for (path in listOf("state", "teams", "problems", "submissions", "submissions/{id}/history", "submissions/{id}/files", "scoreboard", "commentary", "commentary/{id}", "commentary/{id}/history")) {
            val responses = spec.at("paths", "/api/v1/contests/{contestId}/$path", "get", "responses")
            for (code in listOf("200", "404", "503")) {
                assertTrue(responses.at(code, "content", "application/json", "schema").jsonObject.isNotEmpty())
            }
            val resource = path.replace("{id}", "101")
            assertEquals(fixture("contest-not-active"), get("contests/practice/$resource", 503))
            assertEquals(unknown, get("contests/missing/$resource?contestId=practice", 404))
        }
        for ((path, method) in listOf("commentary" to "post", "commentary/{id}" to "put")) {
            val operation = spec.at("paths", "/api/v1/contests/{contestId}/$path", method)
            assertTrue("NoteWrite" in operation.at("requestBody", "content", "application/json", "schema").toString())
            assertTrue("409" in operation.at("responses").jsonObject)
        }
        val malformed = HttpRequest.newBuilder(URI.create("$baseUrl/api/v1/contests/practice/workers"))
            .header("Content-Type", "application/json")
            .POST(HttpRequest.BodyPublishers.ofString("""{"unexpected":"private-input"}"""))
            .build()
        val rejected = http.send(malformed, HttpResponse.BodyHandlers.ofString())
        assertEquals(400, rejected.statusCode())
        assertTrue("private-input" !in rejected.body())
        val workers = "/api/v1/contests/{contestId}/workers"
        assertEquals("listWorkers", spec.at("paths", workers, "get", "operationId").jsonPrimitive.content)
        for ((path, type) in mapOf(
            workers to "WorkerRegistration",
            "$workers/{workerId}/heartbeat" to "WorkerHeartbeat",
            "$workers/{workerId}/release" to "WorkerRelease",
        )) {
            val post = spec.at("paths", path, "post")
            val schema = post.at("requestBody", "content", "application/json", "schema")
            assertEquals("#/components/schemas/$type", schema.at("\$ref").jsonPrimitive.content)
            assertTrue("409" in post.at("responses").jsonObject)
        }
        val generations = "/api/v1/contests/{contestId}/generations"
        val jobs = "/api/v1/contests/{contestId}/recomputation-jobs"
        assertEquals("registerRecomputation", spec.at("paths", jobs, "post", "operationId").jsonPrimitive.content)
        assertEquals("stageRecomputation", spec.at("paths", "$jobs/{jobId}/results", "post", "operationId").jsonPrimitive.content)
        assertEquals("finishRecomputation", spec.at("paths", "$jobs/{jobId}/finish", "post", "operationId").jsonPrimitive.content)
        assertEquals("listGenerations", spec.at("paths", generations, "get", "operationId").jsonPrimitive.content)
        assertEquals("getGeneration", spec.at("paths", "$generations/{generationId}", "get", "operationId").jsonPrimitive.content)
        val results = spec.at("paths", "$generations/{generationId}/analysis", "post")
        val checkpoint = spec.at("paths", "$generations/{generationId}/workers/{workerId}/checkpoint", "put")
        val history = spec.at("paths", "$generations/{generationId}/workers/{workerId}/analysis-history", "post")
        assertEquals("getAnalysisHistory", history.at("operationId").jsonPrimitive.content)
        for ((operation, type) in listOf(results to "AnalysisWrite", checkpoint to "CheckpointWrite", history to "AnalysisHistoryRequest")) {
            val schema = operation.at("requestBody", "content", "application/json", "schema")
            assertEquals("#/components/schemas/$type", schema.at("\$ref").jsonPrimitive.content)
            assertTrue("409" in operation.at("responses").jsonObject)
            assertTrue("410" in operation.at("responses").jsonObject)
        }
        val board = "$generations/{generationId}/scoreboard"
        assertEquals("getGenerationScoreboard", spec.at("paths", board, "get", "operationId").jsonPrimitive.content)
        val put = spec.at("paths", board, "put")
        assertEquals("submitScoreboard", put.at("operationId").jsonPrimitive.content)
        assertEquals("#/components/schemas/ScoreboardWrite", put.at("requestBody", "content", "application/json", "schema", "\$ref").jsonPrimitive.content)
        val feed = spec.at("paths", "$generations/{generationId}/event-feed", "get")
        assertEquals("replayGeneration", feed.at("operationId").jsonPrimitive.content)
        assertEquals("string", feed.at("responses", "200", "content", "application/x-ndjson", "schema", "type").jsonPrimitive.content)
        assertTrue(get("contests/practice/generations").jsonArray.isEmpty())
        assertTrue(spec.at("openapi").jsonPrimitive.content.startsWith("3.1."))
        val operation = spec.at("paths", "/api/v1/contests/{contestId}/status", "get")
        val parameter = operation.at("parameters").jsonArray.single()
        assertEquals("contestId", parameter.at("name").jsonPrimitive.content)
        assertEquals("path", parameter.at("in").jsonPrimitive.content)
        assertEquals("true", parameter.at("required").jsonPrimitive.content)

        fun response(code: String, type: String, example: JsonElement) {
            val content = operation.at("responses", code, "content", "application/json")
            assertEquals("#/components/schemas/$type", content.at("schema", "\$ref").jsonPrimitive.content)
            assertEquals(example, content.at("examples").jsonObject.values.single().at("value"))
            val schema = spec.at("components", "schemas", type)
            val optional = if (type == "ContestStatus") setOf("synchronization", "activeGenerationId", "stagedGeneration", "historyRestricted", "operations", "release") else emptySet()
            assertEquals(example.jsonObject.keys + optional, schema.at("properties").jsonObject.keys)
            assertEquals(example.jsonObject.keys, schema.at("required").jsonArray.map { it.jsonPrimitive.content }.toSet())
        }
        response("200", "ContestStatus", healthy)
        response("404", "ApiError", unknown)
    }

    AutoAnalystClient(baseUrl).use { client ->
        runBlocking {
            val request = Json.decodeFromJsonElement<WorkerRegistration>(fixture("worker-registration"))
            assertEquals(fixture("worker-registration"), Json.encodeToJsonElement(request))
            assertEquals(404, assertFailsWith<ApiException> { client.register("missing", request) }.status)
            val invalid = request.copy(rules = request.rules + request.rules)
            assertEquals(400, assertFailsWith<ApiException> { client.register("practice", invalid) }.status)
            val session = client.register("practice", request)
            val directory = client.workers("practice")
            assertEquals(listOf(session), directory.sessions)
            val example = Json.decodeFromJsonElement<WorkerDirectory>(fixture("workers")).sessions.single()
            val stable = session.copy(sessionId = example.sessionId, lastHeartbeatAt = example.lastHeartbeatAt)
            assertEquals(fixture("workers"), Json.encodeToJsonElement(directory.copy(sessions = listOf(stable))))
            val unavailable = WorkerHeartbeat(session.sessionId, 1, 0)
            assertEquals(410, assertFailsWith<ApiException> { client.heartbeat("practice", "main", unavailable) }.status)
            client.release("practice", "main", session.sessionId)
            assertEquals(409, assertFailsWith<ApiException> { client.register("practice", request) }.status)
            val status = client.contestStatus("practice")
            assertEquals(Json.decodeFromJsonElement<ContestStatus>(healthy), status)
            assertEquals(healthy, Json.encodeToJsonElement(status))
            val failure = assertFailsWith<ApiException> { client.contestStatus("missing") }
            assertEquals(404, failure.status)
            assertEquals(Json.decodeFromJsonElement<ApiError>(unknown), failure.error)
        }
    }
}
