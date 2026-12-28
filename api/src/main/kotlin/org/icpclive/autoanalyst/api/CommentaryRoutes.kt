package org.icpclive.autoanalyst.api

import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.openapi.Operation
import io.ktor.openapi.jsonSchema
import io.ktor.server.plugins.BadRequestException
import io.ktor.server.plugins.ContentTransformationException
import io.ktor.server.request.receive
import io.ktor.server.response.respond
import io.ktor.server.routing.Route
import io.ktor.server.routing.RoutingCall
import io.ktor.server.routing.get
import io.ktor.server.routing.openapi.describe
import io.ktor.server.routing.post
import io.ktor.server.routing.put
import io.ktor.utils.io.ExperimentalKtorApi
import org.icpclive.autoanalyst.model.ApiError
import org.icpclive.autoanalyst.model.v1.Commentary
import org.icpclive.autoanalyst.model.v1.NoteWrite

private val invalidNote = ApiError("invalid_commentary_request", "Check the note, references, revision and request parameters")

private fun RoutingCall.commentaryId() = pathParameters["id"]?.toLongOrNull()?.takeIf { it > 0 } ?: throw UnknownCommentary()

private suspend inline fun <reified T : Any> RoutingCall.commentaryRequest(contest: String, progress: Progress, action: () -> T) {
    if (pathParameters["contestId"] != contest) {
        respond(HttpStatusCode.NotFound, unknownContest)
        return
    }
    try {
        if (!progress.historyReady) throw ContestNotActive()
        respond(action())
    } catch (_: ContestNotActive) {
        respond(HttpStatusCode.ServiceUnavailable, ApiError("contest_not_active", "Contest is not active"))
    } catch (_: UnknownCommentary) {
        respond(HttpStatusCode.NotFound, ApiError("commentary_not_found", "Commentary not found"))
    } catch (_: NoteConflict) {
        respond(HttpStatusCode.Conflict, ApiError("note_conflict", "Conflicting request ID, stale revision or automatic commentary"))
    } catch (_: InvalidNote) {
        respond(HttpStatusCode.BadRequest, invalidNote)
    } catch (_: BadRequestException) {
        respond(HttpStatusCode.BadRequest, invalidNote)
    } catch (_: ContentTransformationException) {
        respond(HttpStatusCode.BadRequest, invalidNote)
    }
}

@OptIn(ExperimentalKtorApi::class)
private inline fun <reified T : Any> Operation.Builder.commentaryOperation(
    name: String,
    title: String,
    item: Boolean,
    write: Boolean = false,
) {
    operationId = name
    summary = title
    parameters {
        path("contestId") {
            schema = jsonSchema<String>()
            required = true
        }
        if (item) {
            path("id") {
                schema = jsonSchema<Long>()
                required = true
            }
        } else if (!write) {
            query("includeRetracted") {
                schema = jsonSchema<Boolean>()
                description = "Include withdrawn messages, default false"
            }
        }
    }
    if (write) {
        requestBody {
            required = true
            ContentType.Application.Json { schema = jsonSchema<NoteWrite>() }
        }
    }
    responses {
        HttpStatusCode.OK {
            description = title
            ContentType.Application.Json { schema = jsonSchema<T>() }
        }
        HttpStatusCode.NotFound {
            description = "Unknown contest or commentary ID"
            ContentType.Application.Json { schema = jsonSchema<ApiError>() }
        }
        HttpStatusCode.ServiceUnavailable {
            description = "Contest is not active"
            ContentType.Application.Json { schema = jsonSchema<ApiError>() }
        }
        if (write || !item) {
            HttpStatusCode.BadRequest {
                description = "Invalid parameters or note"
                ContentType.Application.Json { schema = jsonSchema<ApiError>() }
            }
        }
        if (write) {
            HttpStatusCode.Conflict {
                description = "Conflicting request ID, stale revision or automatic commentary"
                ContentType.Application.Json { schema = jsonSchema<ApiError>() }
            }
        }
    }
}

@OptIn(ExperimentalKtorApi::class)
internal fun Route.commentaryRoutes(contest: String, progress: Progress, store: CommentaryStore) {
    get("/commentary") {
        call.commentaryRequest(contest, progress) {
            val values = call.request.queryParameters.getAll("includeRetracted")
            val include = if (values == null) false else values.singleOrNull()?.toBooleanStrictOrNull() ?: throw InvalidNote()
            store.list(include)
        }
    }.describe { commentaryOperation<List<Commentary>>("listCommentary", "List current commentary by ID", false) }

    get("/commentary/{id}") {
        call.commentaryRequest(contest, progress) { store.get(call.commentaryId()) }
    }.describe { commentaryOperation<Commentary>("getCommentary", "Read the latest revision including withdrawals", true) }

    get("/commentary/{id}/history") {
        call.commentaryRequest(contest, progress) { store.history(call.commentaryId()) }
    }.describe { commentaryOperation<List<Commentary>>("getCommentaryHistory", "Read all revisions in order", true) }

    post("/commentary") {
        call.commentaryRequest(contest, progress) { store.write(null, call.receive<NoteWrite>()) }
    }.describe { commentaryOperation<Commentary>("createNote", "Create an analyst note with a unique request ID", false, true) }

    put("/commentary/{id}") {
        call.commentaryRequest(contest, progress) { store.write(call.commentaryId(), call.receive<NoteWrite>()) }
    }.describe { commentaryOperation<Commentary>("reviseNote", "Replace the expected revision or set note to null to retract", true, true) }
}
