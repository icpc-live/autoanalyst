package org.icpclive.autoanalyst.api

import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.openapi.jsonSchema
import io.ktor.server.response.header
import io.ktor.server.response.respond
import io.ktor.server.response.respondBytesWriter
import io.ktor.server.routing.Route
import io.ktor.server.routing.get
import io.ktor.server.routing.openapi.describe
import io.ktor.utils.io.ExperimentalKtorApi
import io.ktor.utils.io.writeStringUtf8
import org.icpclive.autoanalyst.model.ApiError
import org.icpclive.autoanalyst.model.v1.AnalysisFrame

@OptIn(ExperimentalKtorApi::class)
internal fun Route.analysisRoute(contest: String, progress: Progress, feed: AnalysisFeed) {
    val ndjson = ContentType("application", "x-ndjson")
    get("/analysis-feed") {
        if (call.pathParameters["contestId"] != contest) {
            call.respond(HttpStatusCode.NotFound, unknownContest)
            return@get
        }
        val boundary = if (progress.ready) feed.head() else null
        if (boundary == null) {
            call.respond(HttpStatusCode.ServiceUnavailable, ApiError("contest_not_active", "Contest is not active"))
            return@get
        }
        val values = call.request.queryParameters.getAll("after") ?: listOf("0")
        val after = values.singleOrNull()?.toLongOrNull()
        if (after == null || after !in 0..boundary) {
            call.respond(HttpStatusCode.BadRequest, ApiError("invalid_cursor", "Expected one nonnegative after value within the analysis feed"))
            return@get
        }
        call.response.header("Cache-Control", "no-store")
        call.response.header("X-Accel-Buffering", "no")
        call.respondBytesWriter(contentType = ndjson) {
            feed.stream(after, boundary) { page ->
                check(progress.ready) { "Analysis stream suspended" }
                writeStringUtf8(page)
                flush()
            }
        }
    }.describe {
        operationId = "followAnalysis"
        summary = "Replay and follow visible contest changes"
        description = "Each nonempty NDJSON line is an AnalysisFrame. One sync-complete marker separates replay from live delivery."
        parameters {
            path("contestId") {
                schema = jsonSchema<String>()
                required = true
            }
            query("after") {
                schema = jsonSchema<Long>()
                description = "Exclusive contest-wide analysis cursor. Default 0."
            }
        }
        responses {
            HttpStatusCode.OK {
                description = "One frame per line, with blank lines during idle periods"
                ndjson { schema = jsonSchema<AnalysisFrame>() }
            }
            HttpStatusCode.BadRequest {
                description = "Invalid cursor"
                ContentType.Application.Json { schema = jsonSchema<ApiError>() }
            }
            HttpStatusCode.NotFound {
                description = "Unknown contest"
                ContentType.Application.Json { schema = jsonSchema<ApiError>() }
            }
            HttpStatusCode.ServiceUnavailable {
                description = "Contest is not active"
                ContentType.Application.Json { schema = jsonSchema<ApiError>() }
            }
        }
    }
}
