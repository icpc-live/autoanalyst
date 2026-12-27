package org.icpclive.autoanalyst.api

import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.openapi.Operation
import io.ktor.openapi.jsonSchema
import io.ktor.server.request.contentType
import io.ktor.server.request.receiveStream
import io.ktor.server.response.respond
import io.ktor.server.routing.Route
import io.ktor.server.routing.RoutingCall
import io.ktor.server.routing.get
import io.ktor.server.routing.openapi.describe
import io.ktor.server.routing.put
import io.ktor.utils.io.ExperimentalKtorApi
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import org.icpclive.autoanalyst.model.ApiError
import org.icpclive.autoanalyst.model.v1.GenerationState
import org.icpclive.autoanalyst.model.v1.Scoreboard
import org.icpclive.autoanalyst.model.v1.ScoreboardReceipt
import org.icpclive.autoanalyst.model.v1.ScoreboardWrite
import java.io.IOException
import java.util.zip.GZIPInputStream

private const val PATH = "/generations/{generationId}/scoreboard"
private const val MAX_SNAPSHOT_BYTES = 16 * 1024 * 1024
private val retired = ApiError("generation_aborted", "Generation was replaced")

private suspend fun RoutingCall.readBoard(): ScoreboardWrite {
    if (!request.contentType().match(ContentType.Application.Json) || !request.headers[HttpHeaders.ContentEncoding].equals("gzip", true)) {
        throw InvalidScoreboard()
    }
    return try {
        withContext(Dispatchers.IO) {
            val bytes = GZIPInputStream(receiveStream()).use { it.readNBytes(MAX_SNAPSHOT_BYTES + 1) }
            if (bytes.size > MAX_SNAPSHOT_BYTES) throw InvalidScoreboard()
            Json.decodeFromString<ScoreboardWrite>(bytes.decodeToString(throwOnInvalidSequence = true))
        }
    } catch (_: IOException) {
        throw InvalidScoreboard()
    } catch (_: SerializationException) {
        throw InvalidScoreboard()
    }
}

@OptIn(ExperimentalKtorApi::class)
internal fun Route.scoreboardRoutes(contestId: String, generations: GenerationStore, boards: ScoreboardStore) {
    get(PATH) {
        val generation = call.resolveGeneration(contestId, generations) ?: return@get
        if (generation.state == GenerationState.ABORTED) {
            call.respond(HttpStatusCode.Gone, retired)
            return@get
        }
        val board = boards.read(generation.id)
        if (board == null) {
            call.respond(HttpStatusCode.NotFound, ApiError("scoreboard_unavailable", "No snapshot for this generation yet"))
        } else {
            call.respond(board)
        }
    }.describe {
        operationId = "getGenerationScoreboard"
        summary = "Read the latest private scoreboard for this generation"
        scoreboardContract(false)
    }
    put(PATH) {
        val generation = call.resolveGeneration(contestId, generations) ?: return@put
        try {
            call.respond(boards.write(generation.id, call.readBoard()))
        } catch (_: InvalidScoreboard) {
            call.respond(HttpStatusCode.BadRequest, ApiError("invalid_scoreboard", "Expected a complete gzip-compressed scoreboard for this generation"))
        } catch (_: WorkerConflict) {
            call.respond(HttpStatusCode.Conflict, ApiError("worker_conflict", "Current scoreboard owner required"))
        } catch (_: ScoreboardConflict) {
            call.respond(HttpStatusCode.Conflict, ApiError("scoreboard_conflict", "Stale or conflicting scoreboard"))
        } catch (_: ObsoleteGeneration) {
            call.respond(HttpStatusCode.Gone, retired)
        }
    }.describe {
        operationId = "submitScoreboard"
        summary = "Replace the complete generation scoreboard as its current owner"
        scoreboardContract(true)
    }
}

@OptIn(ExperimentalKtorApi::class)
private fun Operation.Builder.scoreboardContract(write: Boolean) {
    parameters {
        path("contestId") {
            schema = jsonSchema<String>()
            required = true
        }
        path("generationId") {
            schema = jsonSchema<Long>()
            required = true
        }
        if (write) {
            header(HttpHeaders.ContentEncoding) {
                schema = jsonSchema<String>()
                description = "gzip"
                required = true
            }
        }
    }
    if (write) {
        requestBody {
            required = true
            ContentType.Application.Json { schema = jsonSchema<ScoreboardWrite>() }
        }
    }
    responses {
        HttpStatusCode.OK {
            description = if (write) "Accepted revision" else "Latest scoreboard"
            ContentType.Application.Json { schema = if (write) jsonSchema<ScoreboardReceipt>() else jsonSchema<Scoreboard>() }
        }
        if (write) {
            HttpStatusCode.BadRequest {
                description = "Invalid compressed snapshot or input position"
                ContentType.Application.Json { schema = jsonSchema<ApiError>() }
            }
            HttpStatusCode.Conflict {
                description = "Stale session, ownership, revision or input conflict"
                ContentType.Application.Json { schema = jsonSchema<ApiError>() }
            }
        }
        HttpStatusCode.NotFound {
            description = "Unknown contest, generation or missing snapshot"
            ContentType.Application.Json { schema = jsonSchema<ApiError>() }
        }
        HttpStatusCode.Gone {
            description = "Retired generation"
            ContentType.Application.Json { schema = jsonSchema<ApiError>() }
        }
        HttpStatusCode.ServiceUnavailable {
            description = "Source synchronization in progress"
            ContentType.Application.Json { schema = jsonSchema<ApiError>() }
        }
    }
}
