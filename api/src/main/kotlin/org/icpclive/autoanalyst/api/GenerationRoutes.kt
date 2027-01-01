package org.icpclive.autoanalyst.api

import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.openapi.jsonSchema
import io.ktor.server.response.respond
import io.ktor.server.response.respondBytesWriter
import io.ktor.server.routing.Route
import io.ktor.server.routing.RoutingCall
import io.ktor.server.routing.get
import io.ktor.server.routing.openapi.describe
import io.ktor.utils.io.ExperimentalKtorApi
import io.ktor.utils.io.writeStringUtf8
import kotlinx.serialization.json.Json
import org.icpclive.autoanalyst.model.ApiError
import org.icpclive.autoanalyst.model.v1.Generation
import org.icpclive.autoanalyst.model.v1.WorkerFrame

private val ndjson = ContentType("application", "x-ndjson")
private val unknownGeneration = ApiError("generation_not_found", "Generation not found")
private val invalidCursor = ApiError("invalid_cursor", "Expected 0 <= after <= through and boundary <= through <= head")

internal suspend fun RoutingCall.resolveGeneration(contestId: String, store: GenerationStore): Generation? {
    if (pathParameters["contestId"] != contestId) {
        respond(HttpStatusCode.NotFound, unknownContest)
        return null
    }
    if (!store.progress.ready) {
        respond(HttpStatusCode.ServiceUnavailable, ApiError("synchronizing", "Generation unavailable during synchronization"))
        return null
    }
    val generation = pathParameters["generationId"]?.toLongOrNull()?.let { store.generation(it) }
    if (generation == null) respond(HttpStatusCode.NotFound, unknownGeneration)
    return generation
}

@OptIn(ExperimentalKtorApi::class)
internal fun Route.generationRoutes(contestId: String, store: GenerationStore) {
    get("/generations") {
        if (call.pathParameters["contestId"] != contestId) {
            call.respond(HttpStatusCode.NotFound, unknownContest)
            return@get
        }
        call.respond(if (store.progress.ready) store.generations() else emptyList())
    }.describe {
        operationId = "listGenerations"
        summary = "Discover contest generations, newest first"
        parameters {
            path("contestId") {
                schema = jsonSchema<String>()
                required = true
            }
        }
        responses {
            HttpStatusCode.OK {
                description = "Known generations, including aborted reconstructions"
                ContentType.Application.Json { schema = jsonSchema<List<Generation>>() }
            }
            HttpStatusCode.NotFound {
                description = "Unknown contest"
                ContentType.Application.Json { schema = jsonSchema<ApiError>() }
            }
        }
    }

    get("/generations/{generationId}") {
        val generation = call.resolveGeneration(contestId, store) ?: return@get
        call.respond(generation)
    }.describe {
        operationId = "getGeneration"
        summary = "Read generation state and synchronization boundary"
        parameters {
            path("contestId") {
                schema = jsonSchema<String>()
                required = true
            }
            path("generationId") {
                schema = jsonSchema<Long>()
                required = true
            }
        }
        responses {
            HttpStatusCode.OK {
                description = "Generation metadata"
                ContentType.Application.Json { schema = jsonSchema<Generation>() }
            }
            HttpStatusCode.ServiceUnavailable {
                description = "Source synchronization in progress"
                ContentType.Application.Json { schema = jsonSchema<ApiError>() }
            }
            HttpStatusCode.NotFound {
                description = "Unknown contest or generation"
                ContentType.Application.Json { schema = jsonSchema<ApiError>() }
            }
        }
    }

    get("/generations/{generationId}/event-feed") {
        val generation = call.resolveGeneration(contestId, store) ?: return@get
        if (generation.id != store.progress.targetId) {
            call.respond(HttpStatusCode.Gone, ApiError("generation_aborted", "Generation was replaced"))
            return@get
        }
        val values = call.request.queryParameters.getAll("after") ?: listOf("0")
        val after = values.singleOrNull()?.toLongOrNull()
        val bounds = call.request.queryParameters.getAll("through")
        val through = if (bounds == null) generation.throughSequence else bounds.singleOrNull()?.toLongOrNull()
        if (through == null || through !in generation.boundarySequence..generation.throughSequence || after == null || after !in 0..through) {
            call.respond(HttpStatusCode.BadRequest, invalidCursor)
            return@get
        }
        call.respondBytesWriter(contentType = ndjson) {
            var cursor: Long = after
            val pinned = generation.copy(throughSequence = through)
            while (cursor < through) {
                // Release the PostgreSQL connection before waiting on a slow worker.
                for (frame in store.page(pinned, cursor)) {
                    writeStringUtf8(Json.encodeToString<WorkerFrame>(frame) + "\n")
                    cursor = frame.sequence
                }
                flush()
            }
            writeStringUtf8(Json.encodeToString<WorkerFrame>(WorkerFrame.SyncComplete(cursor, generation.boundarySequence)) + "\n")
        }
    }.describe {
        operationId = "replayGeneration"
        summary = "Replay one finite generation as NDJSON"
        description = "Contiguous update frames after the exclusive cursor, then sync-complete at throughSequence with the original boundary when it differs."
        parameters {
            path("contestId") {
                schema = jsonSchema<String>()
                required = true
            }
            path("generationId") {
                schema = jsonSchema<Long>()
                required = true
            }
            query("after") {
                schema = jsonSchema<Long>()
                description = "Last applied sequence, default 0"
            }
            query("through") {
                schema = jsonSchema<Long>()
                description = "Inclusive replay limit between the activation boundary and the current head"
            }
        }
        responses {
            HttpStatusCode.OK {
                description = "One worker frame per line"
                ndjson { schema = jsonSchema<String>() }
            }
            HttpStatusCode.BadRequest {
                description = "Invalid cursor"
                ContentType.Application.Json { schema = jsonSchema<ApiError>() }
            }
            HttpStatusCode.NotFound {
                description = "Unknown contest or generation"
                ContentType.Application.Json { schema = jsonSchema<ApiError>() }
            }
            HttpStatusCode.Gone {
                description = "Generation aborted"
                ContentType.Application.Json { schema = jsonSchema<ApiError>() }
            }
            HttpStatusCode.ServiceUnavailable {
                description = "Source synchronization in progress"
                ContentType.Application.Json { schema = jsonSchema<ApiError>() }
            }
        }
    }
}
