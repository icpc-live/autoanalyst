package org.icpclive.autoanalyst.client

import io.ktor.client.HttpClient
import io.ktor.client.call.body
import io.ktor.client.engine.cio.CIO
import io.ktor.client.plugins.HttpRequestRetry
import io.ktor.client.plugins.HttpTimeout
import io.ktor.client.plugins.HttpTimeoutConfig
import io.ktor.client.plugins.contentnegotiation.ContentNegotiation
import io.ktor.client.plugins.timeout
import io.ktor.client.request.HttpRequestBuilder
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.parameter
import io.ktor.client.request.post
import io.ktor.client.request.prepareGet
import io.ktor.client.request.put
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsChannel
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.http.Url
import io.ktor.http.appendPathSegments
import io.ktor.http.contentType
import io.ktor.http.takeFrom
import io.ktor.serialization.kotlinx.json.json
import io.ktor.utils.io.readLine
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.serialization.json.Json
import org.icpclive.autoanalyst.model.ApiError
import org.icpclive.autoanalyst.model.ContestStatus
import org.icpclive.autoanalyst.model.v1.ActivityReport
import org.icpclive.autoanalyst.model.v1.AnalysisFrame
import org.icpclive.autoanalyst.model.v1.AnalysisHistory
import org.icpclive.autoanalyst.model.v1.AnalysisHistoryRequest
import org.icpclive.autoanalyst.model.v1.AnalysisWrite
import org.icpclive.autoanalyst.model.v1.CheckpointWrite
import org.icpclive.autoanalyst.model.v1.Commentary
import org.icpclive.autoanalyst.model.v1.ContestState
import org.icpclive.autoanalyst.model.v1.EditBatch
import org.icpclive.autoanalyst.model.v1.EditPage
import org.icpclive.autoanalyst.model.v1.EditReceipt
import org.icpclive.autoanalyst.model.v1.FileDirectory
import org.icpclive.autoanalyst.model.v1.Generation
import org.icpclive.autoanalyst.model.v1.MappingRevision
import org.icpclive.autoanalyst.model.v1.MappingWrite
import org.icpclive.autoanalyst.model.v1.NoteWrite
import org.icpclive.autoanalyst.model.v1.Problem
import org.icpclive.autoanalyst.model.v1.RecomputeBatch
import org.icpclive.autoanalyst.model.v1.RecomputeFinish
import org.icpclive.autoanalyst.model.v1.RecomputeJob
import org.icpclive.autoanalyst.model.v1.RecomputeReceipt
import org.icpclive.autoanalyst.model.v1.RecomputeReport
import org.icpclive.autoanalyst.model.v1.RecomputeRequest
import org.icpclive.autoanalyst.model.v1.ResultRef
import org.icpclive.autoanalyst.model.v1.Run
import org.icpclive.autoanalyst.model.v1.Scoreboard
import org.icpclive.autoanalyst.model.v1.ScoreboardReceipt
import org.icpclive.autoanalyst.model.v1.ScoreboardWrite
import org.icpclive.autoanalyst.model.v1.SubmissionFiles
import org.icpclive.autoanalyst.model.v1.SubmissionRevision
import org.icpclive.autoanalyst.model.v1.Team
import org.icpclive.autoanalyst.model.v1.Timeline
import org.icpclive.autoanalyst.model.v1.WorkerDirectory
import org.icpclive.autoanalyst.model.v1.WorkerFrame
import org.icpclive.autoanalyst.model.v1.WorkerHeartbeat
import org.icpclive.autoanalyst.model.v1.WorkerProgress
import org.icpclive.autoanalyst.model.v1.WorkerRegistration
import org.icpclive.autoanalyst.model.v1.WorkerRelease
import org.icpclive.autoanalyst.model.v1.WorkerSession
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.util.zip.GZIPOutputStream

class IncompleteFeed : IllegalStateException("Worker feed ended before synchronization")

class AnalysisFeedClosed : IOException("Analysis stream ended unexpectedly")

class ApiException(val status: Int, val error: ApiError?) : Exception("AutoAnalyst HTTP $status")

class AutoAnalystClient(baseUrl: String) : AutoCloseable {
    private val base = Url(baseUrl)
    private val http = HttpClient(CIO) {
        followRedirects = false
        install(ContentNegotiation) {
            json(Json { ignoreUnknownKeys = true })
        }
        install(HttpRequestRetry) {
            maxRetries = 2
            retryIf { request, response ->
                request.method == HttpMethod.Get && response.status.value in 502..504
            }
            retryOnExceptionIf { request, cause -> request.method == HttpMethod.Get && cause is IOException }
            exponentialDelay()
        }
        install(HttpTimeout) {
            connectTimeoutMillis = 3_000
            requestTimeoutMillis = 10_000
            socketTimeoutMillis = 10_000
        }
    }

    private fun HttpRequestBuilder.contestPath(contestId: String, vararg path: String) {
        url {
            takeFrom(base)
            appendPathSegments("api", "v1", "contests", contestId, *path, encodeSlash = true)
        }
    }

    private suspend fun HttpResponse.checked(): HttpResponse = when (status) {
        HttpStatusCode.OK -> this
        HttpStatusCode.Conflict, HttpStatusCode.BadRequest, HttpStatusCode.NotFound, HttpStatusCode.Gone -> throw ApiException(status.value, body<ApiError>())
        else -> throw ApiException(status.value, null)
    }

    suspend fun contestStatus(contestId: String): ContestStatus = http.get { contestPath(contestId, "status") }.checked().body()

    suspend fun submissionFiles(contestId: String, id: String, generationId: Long? = null): SubmissionFiles = http.get {
        contestPath(contestId, "submissions", id, "files")
        parameter("generationId", generationId)
    }.checked().body()

    suspend fun submissionArchive(contestId: String, id: String, index: Int, generationId: Long? = null): ByteArray = http.get {
        contestPath(contestId, "submissions", id, "files", index.toString())
        parameter("generationId", generationId)
    }.checked().body()

    suspend fun retrySubmissionFiles(contestId: String, id: String): SubmissionFiles = http.post {
        contestPath(contestId, "submissions", id, "files", "retry")
    }.checked().body()

    suspend fun contestState(contestId: String): ContestState = http.get { contestPath(contestId, "state") }.checked().body()

    suspend fun activity(contestId: String, teamId: String? = null, problemId: String? = null, groupId: String? = null, bucketMs: Long = 60000): ActivityReport = http.get {
        when {
            teamId != null -> contestPath(contestId, "teams", teamId, "activity")
            problemId != null -> contestPath(contestId, "problems", problemId, "activity")
            else -> contestPath(contestId, "activity")
        }
        if (teamId != null) parameter("problemId", problemId)
        parameter("groupId", groupId)
        parameter("bucketMs", bucketMs)
    }.checked().body()

    suspend fun edits(contestId: String, offset: Int = 0, limit: Int = 100): EditPage = http.get {
        contestPath(contestId, "edits")
        parameter("offset", offset)
        parameter("limit", limit)
    }.checked().body()

    suspend fun mapFile(contestId: String, id: String, write: MappingWrite): MappingRevision = http.put {
        contestPath(contestId, "file-mappings", id)
        contentType(ContentType.Application.Json)
        setBody(write)
    }.checked().body()

    suspend fun files(contestId: String, teamId: String? = null, atMs: Long? = null): FileDirectory = http.get {
        contestPath(contestId, "files")
        parameter("teamId", teamId)
        parameter("atMs", atMs)
    }.checked().body()

    suspend fun submitEdits(contestId: String, batchId: String, batch: EditBatch): EditReceipt = http.put {
        contestPath(contestId, "edit-batches", batchId)
        contentType(ContentType.Application.Json)
        setBody(batch)
    }.checked().body()

    suspend fun timeline(contestId: String, teamId: String? = null, problemId: String? = null, fromMs: Long? = null, untilMs: Long? = null, includeRetracted: Boolean = false): Timeline = http.get {
        contestPath(contestId, "timeline")
        parameter("teamId", teamId)
        parameter("problemId", problemId)
        parameter("fromMs", fromMs)
        parameter("untilMs", untilMs)
        parameter("includeRetracted", includeRetracted)
    }.checked().body()

    suspend fun teams(contestId: String): List<Team> = http.get { contestPath(contestId, "teams") }.checked().body()

    suspend fun problems(contestId: String): List<Problem> = http.get { contestPath(contestId, "problems") }.checked().body()

    suspend fun submissions(contestId: String): List<Run> = http.get { contestPath(contestId, "submissions") }.checked().body()

    suspend fun submissionHistory(contestId: String, id: String): List<SubmissionRevision> = http.get { contestPath(contestId, "submissions", id, "history") }.checked().body()

    suspend fun activeScoreboard(contestId: String): Scoreboard = http.get { contestPath(contestId, "scoreboard") }.checked().body()

    suspend fun commentary(contestId: String, includeRetracted: Boolean = false): List<Commentary> = http.get {
        contestPath(contestId, "commentary")
        if (includeRetracted) parameter("includeRetracted", true)
    }.checked().body()

    suspend fun commentaryItem(contestId: String, id: Long): Commentary = http.get { contestPath(contestId, "commentary", id.toString()) }.checked().body()

    suspend fun commentaryHistory(contestId: String, id: Long): List<Commentary> = http.get { contestPath(contestId, "commentary", id.toString(), "history") }.checked().body()

    suspend fun createNote(contestId: String, request: NoteWrite): Commentary = http.post {
        contestPath(contestId, "commentary")
        contentType(ContentType.Application.Json)
        setBody(request)
    }.checked().body()

    suspend fun reviseNote(contestId: String, id: Long, request: NoteWrite): Commentary = http.put {
        contestPath(contestId, "commentary", id.toString())
        contentType(ContentType.Application.Json)
        setBody(request)
    }.checked().body()

    suspend fun recompute(contestId: String, request: RecomputeRequest): RecomputeJob = http.post {
        contestPath(contestId, "recomputation-jobs")
        contentType(ContentType.Application.Json)
        setBody(request)
    }.checked().body()

    suspend fun stageRecomputation(contestId: String, jobId: String, batch: RecomputeBatch): RecomputeReceipt = http.post {
        contestPath(contestId, "recomputation-jobs", jobId, "results")
        contentType(ContentType.Application.Json)
        setBody(batch)
    }.checked().body()

    suspend fun finishRecomputation(contestId: String, jobId: String, finish: RecomputeFinish): RecomputeReport = http.post {
        contestPath(contestId, "recomputation-jobs", jobId, "finish")
        timeout {
            requestTimeoutMillis = 120_000
            socketTimeoutMillis = 120_000
        }
        contentType(ContentType.Application.Json)
        setBody(finish)
    }.checked().body()

    suspend fun workers(contestId: String): WorkerDirectory = http.get { contestPath(contestId, "workers") }.checked().body()

    suspend fun register(contestId: String, registration: WorkerRegistration): WorkerSession = http.post {
        contestPath(contestId, "workers")
        contentType(ContentType.Application.Json)
        setBody(registration)
    }.checked().body()

    suspend fun heartbeat(contestId: String, workerId: String, heartbeat: WorkerHeartbeat): WorkerSession = http.post {
        contestPath(contestId, "workers", workerId, "heartbeat")
        contentType(ContentType.Application.Json)
        setBody(heartbeat)
    }.checked().body()

    suspend fun release(contestId: String, workerId: String, sessionId: String): WorkerSession = http.post {
        contestPath(contestId, "workers", workerId, "release")
        contentType(ContentType.Application.Json)
        setBody(WorkerRelease(sessionId))
    }.checked().body()

    suspend fun analysisHistory(contestId: String, generationId: Long, workerId: String, request: AnalysisHistoryRequest): AnalysisHistory = http.post {
        contestPath(contestId, "generations", generationId.toString(), "workers", workerId, "analysis-history")
        contentType(ContentType.Application.Json)
        setBody(request)
    }.checked().body()

    suspend fun submitAnalysis(contestId: String, generationId: Long, request: AnalysisWrite): ResultRef = http.post {
        contestPath(contestId, "generations", generationId.toString(), "analysis")
        contentType(ContentType.Application.Json)
        setBody(request)
    }.checked().body()

    suspend fun completeWork(contestId: String, generationId: Long, workerId: String, request: CheckpointWrite): WorkerProgress = http.put {
        contestPath(contestId, "generations", generationId.toString(), "workers", workerId, "checkpoint")
        contentType(ContentType.Application.Json)
        setBody(request)
    }.checked().body()

    suspend fun scoreboard(contestId: String, generationId: Long): Scoreboard? = try {
        http.get { contestPath(contestId, "generations", generationId.toString(), "scoreboard") }.checked().body<Scoreboard>()
    } catch (e: ApiException) {
        if (e.status == 404 && e.error?.code == "scoreboard_unavailable") null else throw e
    }

    suspend fun submitScoreboard(contestId: String, request: ScoreboardWrite): ScoreboardReceipt {
        val bytes = ByteArrayOutputStream()
        GZIPOutputStream(bytes).use { it.write(Json.encodeToString(request).encodeToByteArray()) }
        return http.put {
            contestPath(contestId, "generations", request.snapshot.generationId.toString(), "scoreboard")
            contentType(ContentType.Application.Json)
            header(HttpHeaders.ContentEncoding, "gzip")
            setBody(bytes.toByteArray())
        }.checked().body()
    }

    suspend fun generations(contestId: String): List<Generation> = http.get { contestPath(contestId, "generations") }.checked().body()

    suspend fun generation(contestId: String, id: Long): Generation = http.get { contestPath(contestId, "generations", id.toString()) }.checked().body()

    // A collector owns its applied cursor. Never reconnect on its behalf after delivering a frame.
    fun eventFeed(contestId: String, id: Long, after: Long = 0, through: Long? = null): Flow<WorkerFrame> = flow {
        http.prepareGet {
            contestPath(contestId, "generations", id.toString(), "event-feed")
            parameter("after", after)
            parameter("through", through)
            timeout {
                requestTimeoutMillis = HttpTimeoutConfig.INFINITE_TIMEOUT_MS
                socketTimeoutMillis = 30_000
            }
        }.execute { response ->
            val channel = response.checked().bodyAsChannel()
            check(response.contentType()?.match(ContentType("application", "x-ndjson")) == true)
            var cursor = after
            var complete = false
            while (true) {
                val line = channel.readLine() ?: break
                check(!complete) { "Unexpected frame after finite synchronization boundary" }
                val frame = Json.decodeFromString<WorkerFrame>(line)
                when (frame) {
                    is WorkerFrame.Update -> {
                        check(frame.sequence == cursor + 1) { "Worker feed sequence gap" }
                        cursor = frame.sequence
                    }

                    is WorkerFrame.SyncComplete -> {
                        check(through == null || cursor == through) { "Unexpected recomputation boundary" }
                        check(frame.throughSequence == cursor) { "Worker feed boundary mismatch" }
                        check(frame.boundarySequence in 1..cursor) { "Invalid activation boundary" }
                        complete = true
                    }
                }
                emit(frame)
            }
            if (!complete) throw IncompleteFeed()
        }
    }

    // One connection per collection. The consumer reconnects with the cursor
    // it actually applied, which can be behind the last frame it received.
    fun analysisFeed(contestId: String, after: Long = 0): Flow<AnalysisFrame> = flow {
        http.prepareGet {
            contestPath(contestId, "analysis-feed")
            parameter("after", after)
            timeout {
                requestTimeoutMillis = HttpTimeoutConfig.INFINITE_TIMEOUT_MS
                socketTimeoutMillis = 30_000
            }
        }.execute { response ->
            val channel = response.checked().bodyAsChannel()
            check(response.contentType()?.match(ContentType("application", "x-ndjson")) == true)
            var cursor = after
            var synchronized = false
            while (true) {
                val line = channel.readLine() ?: throw AnalysisFeedClosed()
                if (line.isBlank()) continue
                val frame = Json.decodeFromString<AnalysisFrame>(line)
                when (frame) {
                    is AnalysisFrame.Event -> {
                        check(frame.sequence == cursor + 1) { "Analysis feed sequence gap" }
                        cursor = frame.sequence
                    }

                    is AnalysisFrame.SyncComplete -> {
                        check(!synchronized && frame.throughSequence == cursor) { "Unexpected analysis feed boundary" }
                        synchronized = true
                    }
                }
                emit(frame)
            }
        }
    }

    override fun close() = http.close()
}
