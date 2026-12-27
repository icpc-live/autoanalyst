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
import io.ktor.utils.io.ExperimentalKtorApi
import org.icpclive.autoanalyst.model.ApiError
import org.icpclive.autoanalyst.model.v1.WorkerDirectory
import org.icpclive.autoanalyst.model.v1.WorkerHeartbeat
import org.icpclive.autoanalyst.model.v1.WorkerRegistration
import org.icpclive.autoanalyst.model.v1.WorkerRelease
import org.icpclive.autoanalyst.model.v1.WorkerSession

private val invalidRequest = ApiError("invalid_worker_request", "Invalid worker request")

private suspend inline fun <reified T : Any> RoutingCall.workerRequest(contestId: String, action: (T) -> WorkerSession) {
    if (pathParameters["contestId"] != contestId) {
        respond(HttpStatusCode.NotFound, unknownContest)
        return
    }
    try {
        respond(action(receive<T>()))
    } catch (_: BadRequestException) {
        respond(HttpStatusCode.BadRequest, invalidRequest)
    } catch (_: ContentTransformationException) {
        respond(HttpStatusCode.BadRequest, invalidRequest)
    } catch (_: InvalidWorkerRequest) {
        respond(HttpStatusCode.BadRequest, invalidRequest)
    } catch (_: WorkerConflict) {
        respond(HttpStatusCode.Conflict, ApiError("worker_conflict", "Conflicting ownership or stale worker session"))
    } catch (_: ObsoleteGeneration) {
        respond(HttpStatusCode.Gone, ApiError("generation_unavailable", "Generation unavailable"))
    }
}

@OptIn(ExperimentalKtorApi::class)
private inline fun <reified T : Any> Operation.Builder.workerOperation(id: String, title: String) {
    operationId = id
    summary = title
    parameters {
        path("contestId") {
            schema = jsonSchema<String>()
            required = true
        }
        if (T::class != WorkerRegistration::class) {
            path("workerId") {
                schema = jsonSchema<String>()
                required = true
            }
        }
    }
    requestBody {
        required = true
        ContentType.Application.Json { schema = jsonSchema<T>() }
    }
    responses {
        HttpStatusCode.OK {
            description = "Worker session"
            ContentType.Application.Json { schema = jsonSchema<WorkerSession>() }
        }
        HttpStatusCode.BadRequest {
            description = "Invalid worker request"
            ContentType.Application.Json { schema = jsonSchema<ApiError>() }
        }
        HttpStatusCode.NotFound {
            description = "Unknown contest"
            ContentType.Application.Json { schema = jsonSchema<ApiError>() }
        }
        HttpStatusCode.Conflict {
            description = "Conflicting ownership or stale worker session"
            ContentType.Application.Json { schema = jsonSchema<ApiError>() }
        }
        if (T::class == WorkerHeartbeat::class) {
            HttpStatusCode.Gone {
                description = "Generation unavailable"
                ContentType.Application.Json { schema = jsonSchema<ApiError>() }
            }
        }
    }
}

@OptIn(ExperimentalKtorApi::class)
internal fun Route.workerRoutes(contestId: String, store: WorkerStore) {
    get("/workers") {
        if (call.pathParameters["contestId"] != contestId) {
            call.respond(HttpStatusCode.NotFound, unknownContest)
            return@get
        }
        call.respond(store.directory())
    }.describe {
        operationId = "listWorkers"
        summary = "List required workers and current assignments"
        parameters {
            path("contestId") {
                schema = jsonSchema<String>()
                required = true
            }
        }
        responses {
            HttpStatusCode.OK {
                description = "Worker status"
                ContentType.Application.Json { schema = jsonSchema<WorkerDirectory>() }
            }
            HttpStatusCode.NotFound {
                description = "Unknown contest"
                ContentType.Application.Json { schema = jsonSchema<ApiError>() }
            }
        }
    }
    post("/workers") {
        call.workerRequest<WorkerRegistration>(contestId) { store.register(it) }
    }.describe { workerOperation<WorkerRegistration>("registerWorker", "Acquire exclusive worker roles") }
    post("/workers/{workerId}/heartbeat") {
        call.workerRequest<WorkerHeartbeat>(contestId) { store.heartbeat(requireNotNull(call.pathParameters["workerId"]), it) }
    }.describe { workerOperation<WorkerHeartbeat>("heartbeatWorker", "Report liveness and observed position") }
    post("/workers/{workerId}/release") {
        call.workerRequest<WorkerRelease>(contestId) { store.release(requireNotNull(call.pathParameters["workerId"]), it.sessionId) }
    }.describe { workerOperation<WorkerRelease>("releaseWorker", "Release this worker session") }
}
