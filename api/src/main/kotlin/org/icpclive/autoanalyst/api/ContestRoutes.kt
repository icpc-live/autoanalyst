package org.icpclive.autoanalyst.api

import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.openapi.ExampleObject
import io.ktor.openapi.GenericElement
import io.ktor.openapi.OpenApiDoc
import io.ktor.openapi.OpenApiInfo
import io.ktor.openapi.jsonSchema
import io.ktor.server.http.content.staticResources
import io.ktor.server.response.respond
import io.ktor.server.response.respondText
import io.ktor.server.routing.Route
import io.ktor.server.routing.get
import io.ktor.server.routing.openapi.describe
import io.ktor.server.routing.openapi.plus
import io.ktor.server.routing.route
import io.ktor.utils.io.ExperimentalKtorApi
import kotlinx.serialization.json.Json
import org.icpclive.autoanalyst.model.ApiError
import org.icpclive.autoanalyst.model.ContestStatus

internal val unknownContest = ApiError("contest_not_found", "Contest not found")

@OptIn(ExperimentalKtorApi::class)
internal fun Route.contestApi(contestId: String, database: Database, store: GenerationStore, requiredWorkers: List<String>, sources: SourceStore, queue: SourceQueue?, heartbeatTimeout: java.time.Duration) {
    val endpoints = route("/api/v1/contests/{contestId}") {
        generationRoutes(contestId, store)
        recomputationRoutes(contestId, store.progress, RecomputationStore(database, contestId))
        analysisRoute(contestId, store.progress, AnalysisFeed(database, contestId))
        activityRoutes(contestId, store.progress, ActiveContest(database, contestId))
        activeRoutes(contestId, store.progress, ActiveContest(database, contestId))
        sourceRoutes(contestId, database, store.progress, sources, queue)
        commentaryRoutes(contestId, store.progress, CommentaryStore(database, contestId))
        scoreboardRoutes(contestId, store, ScoreboardStore(database, contestId))
        workerRoutes(contestId, WorkerStore(database, contestId, requiredWorkers, heartbeatTimeout), store, AnalysisStore(database, contestId))
        get("/status") {
            if (call.pathParameters["contestId"] != contestId) {
                call.respond(HttpStatusCode.NotFound, unknownContest)
                return@get
            }
            call.respond(store.status())
        }.describe {
            operationId = "getContestStatus"
            summary = "Read contest service status"
            description = "Synchronization observations, installed API revisions and active contest diagnostics. Storage and scoreboard fields are omitted during database outages."
            parameters {
                path("contestId") {
                    description = "Configured contest identifier"
                    schema = jsonSchema<String>()
                    required = true
                }
            }
            responses {
                HttpStatusCode.OK {
                    description = "Current status of the contest"
                    ContentType.Application.Json {
                        schema = jsonSchema<ContestStatus>()
                        example("healthy", ExampleObject(value = GenericElement(ContestStatus("practice", true))))
                    }
                }
                HttpStatusCode.NotFound {
                    description = "Unknown contest"
                    ContentType.Application.Json {
                        schema = jsonSchema<ApiError>()
                        example("unknown", ExampleObject(value = GenericElement(unknownContest)))
                    }
                }
            }
        }
    }

    val spec = OpenApiDoc(info = OpenApiInfo("AutoAnalyst internal API", "v1")) + endpoints.descendants()
    val document = Json.encodeToString(spec)
    get("/api/v1/openapi.json") {
        call.respondText(document, ContentType.Application.Json)
    }
    staticResources("/swagger", "swagger")
}
