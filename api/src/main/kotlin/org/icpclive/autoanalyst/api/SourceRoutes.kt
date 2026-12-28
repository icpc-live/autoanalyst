package org.icpclive.autoanalyst.api

import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.openapi.Operation
import io.ktor.openapi.jsonSchema
import io.ktor.server.response.header
import io.ktor.server.response.respond
import io.ktor.server.response.respondBytes
import io.ktor.server.routing.Route
import io.ktor.server.routing.RoutingCall
import io.ktor.server.routing.get
import io.ktor.server.routing.openapi.describe
import io.ktor.server.routing.post
import io.ktor.utils.io.ExperimentalKtorApi
import org.icpclive.autoanalyst.model.ApiError
import org.icpclive.autoanalyst.model.v1.SourceStatus
import org.icpclive.autoanalyst.model.v1.SubmissionFiles

private val zip = ContentType("application", "zip")
private data class SourceRead(val files: SubmissionFiles? = null, val bytes: ByteArray? = null, val retry: Boolean = false)

@OptIn(ExperimentalKtorApi::class)
internal fun Route.sourceRoutes(contest: String, database: Database, progress: Progress, store: SourceStore, queue: SourceQueue?) {
    val active = ActiveContest(database, contest)
    val path = "/submissions/{id}/files"

    suspend fun RoutingCall.readSource(retry: Boolean = false) {
        response.header(HttpHeaders.CacheControl, "no-store")
        if (pathParameters["contestId"] != contest) return respond(HttpStatusCode.NotFound, unknownContest)
        val id = requireNotNull(pathParameters["id"])
        val requested = request.queryParameters.getAll("generationId")
        val generation = requested?.singleOrNull()?.toLongOrNull()
        val rawIndex = pathParameters["index"]
        val index = rawIndex?.toIntOrNull()
        if ((requested != null && (generation == null || generation <= 0 || retry)) || (rawIndex != null && (index == null || index < 0))) {
            return respond(HttpStatusCode.BadRequest, ApiError("invalid_source_request", "Invalid archive index or generation"))
        }
        if (!progress.ready || (generation == null && progress.historyRestricted)) {
            return respond(HttpStatusCode.ServiceUnavailable, ApiError("synchronizing", "Waiting for synchronization"))
        }

        fun ActiveContest.View.read(): SourceRead {
            if (submissions(setOf(id)).isEmpty()) return SourceRead()
            val advertised = queue?.advertised(id) == true
            val scheduled = retry && advertised && store.retry(handle, id)
            val files = if (queue == null) SubmissionFiles(id, SourceStatus.UNAVAILABLE) else store.files(handle, id, advertised)
            val archive = index?.let { files.archives.getOrNull(it) }
            return SourceRead(files, archive?.let { store.archive(handle, it.sha256) }, scheduled)
        }

        // Unscoped callers see only active data. A worker can explicitly select
        // its current target, including the private prefix before activation.
        val result = if (generation == null) {
            active.read { read() } ?: return respond(HttpStatusCode.ServiceUnavailable, ApiError("contest_not_active", "Contest is not active"))
        } else {
            database.transaction { handle ->
                val target = handle.workerTarget(contest)?.takeIf { it.id == generation } ?: return@transaction null
                ActiveContest.View(handle, contest, target).read()
            } ?: return respond(HttpStatusCode.Gone, ApiError("obsolete_generation", "Generation is no longer the worker target"))
        }
        if (result.retry) queue?.schedule(id)
        when {
            result.bytes != null -> respondBytes(result.bytes, zip)
            result.files != null && index == null -> respond(result.files)
            else -> respond(HttpStatusCode.NotFound, ApiError("source_not_found", "Unknown submission or archive"))
        }
    }

    get(path) { call.readSource() }.describe {
        operationId = "getSubmissionFiles"
        summary = "Read source availability and archive manifests without waiting for downloads"
        sourceSpec()
    }
    get("$path/{index}") { call.readSource() }.describe {
        operationId = "getSubmissionArchive"
        summary = "Read an original ZIP by zero-based manifest index"
        sourceSpec(binary = true)
    }
    post("$path/retry") { call.readSource(retry = true) }.describe {
        operationId = "retrySubmissionFiles"
        summary = "Requeue exhausted downloads for a visible submission"
        sourceSpec(retry = true)
    }
}

@OptIn(ExperimentalKtorApi::class)
private fun Operation.Builder.sourceSpec(binary: Boolean = false, retry: Boolean = false) {
    parameters {
        for (name in listOf("contestId", "id")) {
            path(name) {
                schema = jsonSchema<String>()
                required = true
            }
        }
        if (binary) {
            path("index") {
                schema = jsonSchema<Int>()
                required = true
            }
        }
        if (!retry) query("generationId") { schema = jsonSchema<Long>() }
    }
    responses {
        HttpStatusCode.OK {
            description = if (binary) "Original source archive" else "Current source availability"
            if (binary) zip { schema = jsonSchema<String>() } else ContentType.Application.Json { schema = jsonSchema<SubmissionFiles>() }
        }
        for (status in listOf(HttpStatusCode.BadRequest, HttpStatusCode.NotFound, HttpStatusCode.ServiceUnavailable, HttpStatusCode.Gone)) {
            status {
                description = status.description
                ContentType.Application.Json { schema = jsonSchema<ApiError>() }
            }
        }
    }
}
