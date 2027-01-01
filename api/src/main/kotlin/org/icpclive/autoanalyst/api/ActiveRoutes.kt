package org.icpclive.autoanalyst.api

import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.openapi.jsonSchema
import io.ktor.server.response.respond
import io.ktor.server.routing.Route
import io.ktor.server.routing.get
import io.ktor.server.routing.openapi.describe
import io.ktor.utils.io.ExperimentalKtorApi
import org.icpclive.autoanalyst.model.ApiError

internal fun Route.activeRoutes(contestId: String, progress: Progress, active: ActiveContest) {
    resource(contestId, progress, active, "/state", "getActiveContest", "Active generation and effective metadata") { state() }
    resource(contestId, progress, active, "/teams", "listTeams", "Visible contest teams") { state().contest.teams }
    resource(contestId, progress, active, "/problems", "listProblems", "Visible contest problems in ordinal order") { state().contest.problems }
    resource(contestId, progress, active, "/submissions", "listSubmissions", "Current visible submissions by contest time") { submissions() }
    resource(contestId, progress, active, "/submissions/{id}/history", "getSubmissionHistory", "Visible revisions in sequence order, empty for unknown IDs") {
        history(requireNotNull(it))
    }
    resource(contestId, progress, active, "/scoreboard", "getActiveScoreboard", "Latest complete scoreboard with its input position") { scoreboard() }
}

@OptIn(ExperimentalKtorApi::class)
private inline fun <reified T : Any> Route.resource(
    contestId: String,
    progress: Progress,
    active: ActiveContest,
    path: String,
    operation: String,
    label: String,
    crossinline read: ActiveContest.View.(String?) -> T,
) {
    get(path) {
        if (call.pathParameters["contestId"] != contestId) {
            call.respond(HttpStatusCode.NotFound, unknownContest)
            return@get
        }
        val id = call.pathParameters["id"]
        val value = if (progress.ready) {
            active.read { if (progress.historyRestricted && state().generation.id != progress.targetId) null else read(id) }
        } else {
            null
        }
        if (value == null) {
            call.respond(HttpStatusCode.ServiceUnavailable, ApiError("contest_not_active", "Contest is not active"))
        } else {
            call.respond(value)
        }
    }.describe {
        operationId = operation
        summary = label
        parameters {
            path("contestId") {
                schema = jsonSchema<String>()
                required = true
            }
            if ("{id}" in path) {
                path("id") {
                    schema = jsonSchema<String>()
                    required = true
                }
            }
        }
        responses {
            HttpStatusCode.OK {
                description = label
                ContentType.Application.Json { schema = jsonSchema<T>() }
            }
            HttpStatusCode.NotFound {
                description = "Unknown contest"
                ContentType.Application.Json { schema = jsonSchema<ApiError>() }
            }
            HttpStatusCode.ServiceUnavailable {
                description = "Waiting for synchronization or first activation"
                ContentType.Application.Json { schema = jsonSchema<ApiError>() }
            }
        }
    }
}
