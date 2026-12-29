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
import org.icpclive.autoanalyst.model.v1.AnalysisHistory
import org.icpclive.autoanalyst.model.v1.AnalysisHistoryRequest
import org.icpclive.autoanalyst.model.v1.AnalysisWrite
import org.icpclive.autoanalyst.model.v1.CheckpointWrite
import org.icpclive.autoanalyst.model.v1.RecomputeBatch
import org.icpclive.autoanalyst.model.v1.RecomputeFinish
import org.icpclive.autoanalyst.model.v1.RecomputeJob
import org.icpclive.autoanalyst.model.v1.RecomputeReceipt
import org.icpclive.autoanalyst.model.v1.RecomputeReport
import org.icpclive.autoanalyst.model.v1.RecomputeRequest
import org.icpclive.autoanalyst.model.v1.ResultRef
import org.icpclive.autoanalyst.model.v1.WorkerDirectory
import org.icpclive.autoanalyst.model.v1.WorkerHeartbeat
import org.icpclive.autoanalyst.model.v1.WorkerProgress
import org.icpclive.autoanalyst.model.v1.WorkerRegistration
import org.icpclive.autoanalyst.model.v1.WorkerRelease
import org.icpclive.autoanalyst.model.v1.WorkerSession

private val invalidRequest = ApiError("invalid_worker_request", "Invalid worker request")

private suspend inline fun <reified T : Any, reified R : Any> RoutingCall.workerRequest(contestId: String, action: (T) -> R) {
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
    } catch (_: UnknownJob) {
        respond(HttpStatusCode.NotFound, ApiError("unknown_job", "Unknown recomputation job"))
    } catch (_: InvalidWorkerRequest) {
        respond(HttpStatusCode.BadRequest, invalidRequest)
    } catch (_: WorkerConflict) {
        respond(HttpStatusCode.Conflict, ApiError("worker_conflict", "Conflicting ownership or stale worker session"))
    } catch (_: InputAdvanced) {
        respond(HttpStatusCode.Conflict, ApiError("input_advanced", "Refresh the worker feed before submitting this snapshot"))
    } catch (_: AnalysisConflict) {
        respond(HttpStatusCode.Conflict, ApiError("analysis_conflict", "Conflicting or already completed analysis"))
    } catch (_: IncompleteWork) {
        respond(HttpStatusCode.Conflict, ApiError("incomplete_work", "Completion does not match durable results or scoreboard"))
    } catch (_: ObsoleteGeneration) {
        respond(HttpStatusCode.Gone, ApiError("generation_unavailable", "Generation unavailable"))
    }
}

@OptIn(ExperimentalKtorApi::class)
private inline fun <reified T : Any, reified R : Any> Operation.Builder.workerOperation(id: String, title: String) {
    operationId = id
    summary = title
    val job = T::class == RecomputeRequest::class || T::class == RecomputeBatch::class || T::class == RecomputeFinish::class
    val generationWrite = T::class == AnalysisWrite::class || T::class == CheckpointWrite::class || T::class == AnalysisHistoryRequest::class
    parameters {
        path("contestId") {
            schema = jsonSchema<String>()
            required = true
        }
        if (generationWrite) {
            path("generationId") {
                schema = jsonSchema<Long>()
                required = true
            }
        }
        if (job && T::class != RecomputeRequest::class) {
            path("jobId") {
                schema = jsonSchema<String>()
                required = true
            }
        }
        if (!job && T::class != WorkerRegistration::class && T::class != AnalysisWrite::class) {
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
            description = title
            ContentType.Application.Json { schema = jsonSchema<R>() }
        }
        HttpStatusCode.BadRequest {
            description = "Invalid worker request"
            ContentType.Application.Json { schema = jsonSchema<ApiError>() }
        }
        HttpStatusCode.NotFound {
            description = "Unknown contest, generation or job"
            ContentType.Application.Json { schema = jsonSchema<ApiError>() }
        }
        HttpStatusCode.Conflict {
            description = "Conflicting ownership, session, outcome or incomplete work"
            ContentType.Application.Json { schema = jsonSchema<ApiError>() }
        }
        if (generationWrite || job) {
            HttpStatusCode.ServiceUnavailable {
                description = "Source synchronization in progress"
                ContentType.Application.Json { schema = jsonSchema<ApiError>() }
            }
        }
        if (generationWrite || job || T::class == WorkerHeartbeat::class) {
            HttpStatusCode.Gone {
                description = "Generation unavailable"
                ContentType.Application.Json { schema = jsonSchema<ApiError>() }
            }
        }
    }
}

@OptIn(ExperimentalKtorApi::class)
internal fun Route.workerRoutes(contestId: String, store: WorkerStore, generations: GenerationStore, analysis: AnalysisStore) {
    get("/workers") {
        if (call.pathParameters["contestId"] != contestId) {
            call.respond(HttpStatusCode.NotFound, unknownContest)
            return@get
        }
        call.respond(store.directory(generations.progress.ready))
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
        call.workerRequest<WorkerRegistration, WorkerSession>(contestId) { store.register(it) }
    }.describe { workerOperation<WorkerRegistration, WorkerSession>("registerWorker", "Acquire exclusive worker roles") }
    post("/workers/{workerId}/heartbeat") {
        call.workerRequest<WorkerHeartbeat, WorkerSession>(contestId) { store.heartbeat(requireNotNull(call.pathParameters["workerId"]), it) }
    }.describe { workerOperation<WorkerHeartbeat, WorkerSession>("heartbeatWorker", "Report liveness and observed position") }
    post("/workers/{workerId}/release") {
        call.workerRequest<WorkerRelease, WorkerSession>(contestId) { store.release(requireNotNull(call.pathParameters["workerId"]), it.sessionId) }
    }.describe { workerOperation<WorkerRelease, WorkerSession>("releaseWorker", "Release this worker session") }

    post("/generations/{generationId}/workers/{workerId}/analysis-history") {
        val generation = call.resolveGeneration(contestId, generations) ?: return@post
        call.workerRequest<AnalysisHistoryRequest, AnalysisHistory>(contestId) {
            analysis.history(generation.id, requireNotNull(call.pathParameters["workerId"]), it)
        }
    }.describe { workerOperation<AnalysisHistoryRequest, AnalysisHistory>("getAnalysisHistory", "Recover receipts and matching rule evaluations for the current owner") }
    post("/generations/{generationId}/analysis") {
        val generation = call.resolveGeneration(contestId, generations) ?: return@post
        call.workerRequest<AnalysisWrite, ResultRef>(contestId) { analysis.submit(generation.id, it) }
    }.describe { workerOperation<AnalysisWrite, ResultRef>("submitAnalysis", "Store a completed rule evaluation") }
    put("/generations/{generationId}/workers/{workerId}/checkpoint") {
        val generation = call.resolveGeneration(contestId, generations) ?: return@put
        call.workerRequest<CheckpointWrite, WorkerProgress>(contestId) {
            analysis.complete(generation.id, requireNotNull(call.pathParameters["workerId"]), it)
        }
    }.describe { workerOperation<CheckpointWrite, WorkerProgress>("completeWork", "Confirm a range and return contiguous progress") }
}

@OptIn(ExperimentalKtorApi::class)
internal fun Route.recomputationRoutes(contest: String, progress: Progress, jobs: RecomputationStore) {
    suspend fun RoutingCall.ready(): Boolean {
        if (progress.ready) return true
        respond(HttpStatusCode.ServiceUnavailable, ApiError("synchronizing", "Waiting for synchronization"))
        return false
    }
    post("/recomputation-jobs") {
        if (call.ready()) call.workerRequest<RecomputeRequest, RecomputeJob>(contest) { jobs.register(it) }
    }.describe { workerOperation<RecomputeRequest, RecomputeJob>("registerRecomputation", "Register or resume a finite job at a fixed input position") }
    post("/recomputation-jobs/{jobId}/results") {
        if (call.ready()) call.workerRequest<RecomputeBatch, RecomputeReceipt>(contest) { jobs.stage(requireNotNull(call.pathParameters["jobId"]), it) }
    }.describe { workerOperation<RecomputeBatch, RecomputeReceipt>("stageRecomputation", "Stage up to 100 final subject outcomes privately") }
    post("/recomputation-jobs/{jobId}/finish") {
        if (call.ready()) call.workerRequest<RecomputeFinish, RecomputeReport>(contest) { jobs.finish(requireNotNull(call.pathParameters["jobId"]), it) }
    }.describe { workerOperation<RecomputeFinish, RecomputeReport>("finishRecomputation", "Check coverage and conflicts, then preview or apply atomically") }
}
