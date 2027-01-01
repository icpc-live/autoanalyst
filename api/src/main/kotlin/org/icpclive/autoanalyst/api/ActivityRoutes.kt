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
import io.ktor.server.routing.put
import io.ktor.utils.io.ExperimentalKtorApi
import org.icpclive.autoanalyst.model.ApiError
import org.icpclive.autoanalyst.model.v1.ActivityReport
import org.icpclive.autoanalyst.model.v1.EditBatch
import org.icpclive.autoanalyst.model.v1.EditPage
import org.icpclive.autoanalyst.model.v1.EditReceipt
import org.icpclive.autoanalyst.model.v1.FileDirectory
import org.icpclive.autoanalyst.model.v1.MappingRevision
import org.icpclive.autoanalyst.model.v1.MappingWrite
import org.icpclive.autoanalyst.model.v1.Timeline

private val badActivity = ApiError("invalid_activity", "Check the edit batch or timeline filters")

private suspend inline fun <reified T : Any> RoutingCall.activity(contest: String, progress: Progress, active: ActiveContest, prepare: () -> ActiveContest.View.() -> T) {
    if (pathParameters["contestId"] != contest) {
        respond(HttpStatusCode.NotFound, unknownContest)
        return
    }
    try {
        val action = prepare()
        val result = if (progress.ready) active.read { if (progress.historyRestricted && state().generation.id != progress.targetId) null else action() } else null
        if (result == null) respond(HttpStatusCode.ServiceUnavailable, ApiError("contest_not_active", "Contest is not active")) else respond(result)
    } catch (_: BadRequestException) {
        respond(HttpStatusCode.BadRequest, badActivity)
    } catch (_: ContentTransformationException) {
        respond(HttpStatusCode.BadRequest, badActivity)
    } catch (_: InvalidActivity) {
        respond(HttpStatusCode.BadRequest, badActivity)
    } catch (_: MappingConflict) {
        respond(HttpStatusCode.Conflict, ApiError("mapping_conflict", "Conflicting mapping request ID"))
    } catch (_: BatchConflict) {
        respond(HttpStatusCode.Conflict, ApiError("batch_conflict", "Different edits for the same source and batch"))
    }
}

private fun RoutingCall.value(name: String) = request.queryParameters.getAll(name)?.let { it.singleOrNull()?.takeIf(String::isNotBlank) ?: throw InvalidActivity() }
private fun RoutingCall.flag(name: String) = value(name)?.let { it.toBooleanStrictOrNull() ?: throw InvalidActivity() } ?: false
private fun RoutingCall.time(name: String) = value(name)?.let { it.toLongOrNull() ?: throw InvalidActivity() }
private fun RoutingCall.filters(): TimelineFilter {
    val from = time("fromMs") ?: Long.MIN_VALUE
    val until = time("untilMs") ?: Long.MAX_VALUE
    if (from >= until) throw InvalidActivity()
    return TimelineFilter(value("teamId"), value("problemId"), from, until, flag("includeRetracted"), value("groupId"), path = value("path"))
}

@OptIn(ExperimentalKtorApi::class)
private inline fun <reified T : Any> Operation.Builder.activitySpec(write: Boolean, dimension: String? = null) {
    val mapping = T::class == MappingRevision::class
    parameters {
        path("contestId") {
            schema = jsonSchema<String>()
            required = true
        }
        if (write) {
            path(if (mapping) "requestId" else "batchId") {
                schema = jsonSchema<String>()
                required = true
            }
        } else {
            for (name in listOf("teamId", "problemId", "groupId")) {
                if (name == dimension) {
                    path(name) {
                        schema = jsonSchema<String>()
                        required = true
                    }
                } else {
                    query(name) { schema = jsonSchema<String>() }
                }
            }
            if (T::class == ActivityReport::class) {
                query("bucketMs") {
                    schema = jsonSchema<Long>()
                    description = "Width in milliseconds, minimum 1000, default 60000"
                }
            }
            if (T::class == EditPage::class) {
                query("path") { schema = jsonSchema<String>() }
                query("offset") { schema = jsonSchema<Int>() }
                query("limit") { schema = jsonSchema<Int>() }
            }
            query("fromMs") {
                schema = jsonSchema<Long>()
                description = "Inclusive contest time"
            }
            query("untilMs") {
                schema = jsonSchema<Long>()
                description = "Exclusive contest time"
            }
            if (T::class == Timeline::class) query("includeRetracted") { schema = jsonSchema<Boolean>() }
            if (T::class == FileDirectory::class) {
                query("atMs") { schema = jsonSchema<Long>() }
                query("unclassified") { schema = jsonSchema<Boolean>() }
                query("overridden") { schema = jsonSchema<Boolean>() }
            }
        }
    }
    if (write) {
        requestBody {
            required = true
            ContentType.Application.Json { schema = if (mapping) jsonSchema<MappingWrite>() else jsonSchema<EditBatch>() }
        }
    }
    responses {
        HttpStatusCode.OK {
            description = "Accepted"
            ContentType.Application.Json { schema = jsonSchema<T>() }
        }
        HttpStatusCode.BadRequest {
            description = "Invalid batch or filters"
            ContentType.Application.Json { schema = jsonSchema<ApiError>() }
        }
        HttpStatusCode.NotFound {
            description = "Unknown contest"
            ContentType.Application.Json { schema = jsonSchema<ApiError>() }
        }
        HttpStatusCode.ServiceUnavailable {
            description = "Waiting for activation"
            ContentType.Application.Json { schema = jsonSchema<ApiError>() }
        }
        if (write) {
            HttpStatusCode.Conflict {
                description = "Conflicting request identity"
                ContentType.Application.Json { schema = jsonSchema<ApiError>() }
            }
        }
    }
}

@OptIn(ExperimentalKtorApi::class)
internal fun Route.activityRoutes(contest: String, progress: Progress, active: ActiveContest) {
    put("/edit-batches/{batchId}") {
        call.activity<EditReceipt>(contest, progress, active) {
            val id = requireNotNull(call.pathParameters["batchId"])
            val batch = call.receive<EditBatch>()
            return@activity { record(id, batch) }
        }
    }.describe {
        operationId = "submitEdits"
        summary = "Record one immutable batch per source and ID"
        activitySpec<EditReceipt>(true)
    }
    put("/file-mappings/{requestId}") {
        call.activity<MappingRevision>(contest, progress, active) {
            val id = requireNotNull(call.pathParameters["requestId"])
            val write = call.receive<MappingWrite>()
            return@activity { decide(id, write) }
        }
    }.describe {
        operationId = "mapFile"
        summary = "Append an inference or manual decision for an effective contest interval"
        activitySpec<MappingRevision>(true)
    }
    get("/files") {
        call.activity<FileDirectory>(contest, progress, active) {
            val filter = call.filters()
            val at = call.time("atMs")
            val unknown = call.flag("unclassified")
            val manual = call.flag("overridden")
            return@activity { files(scope(filter), at, unknown, manual) }
        }
    }.describe {
        operationId = "files"
        summary = "Read mappings at atMs or the latest edit, including both revision histories"
        activitySpec<FileDirectory>(false)
    }
    get("/edits") {
        call.activity<EditPage>(contest, progress, active) {
            val filter = call.filters()
            val offset = call.time("offset") ?: 0
            val limit = call.time("limit") ?: 100
            return@activity { edits(scope(filter), offset, limit) }
        }
    }.describe {
        operationId = "edits"
        summary = "Page through file observations by contest time and ID"
        activitySpec<EditPage>(false)
    }

    for ((url, dimension, operation) in listOf(
        Triple("/activity", null, "activity"),
        Triple("/teams/{teamId}/activity", "teamId", "teamActivity"),
        Triple("/problems/{problemId}/activity", "problemId", "problemActivity"),
    )) {
        get(url) {
            call.activity<ActivityReport>(contest, progress, active) {
                val filter = call.filters()
                val selected = filter.copy(teamId = call.pathParameters["teamId"] ?: filter.teamId, problemId = call.pathParameters["problemId"] ?: filter.problemId)
                val width = call.time("bucketMs") ?: 60000
                return@activity { activity(scope(selected), width) }
            }
        }.describe {
            operationId = operation
            summary = "Summarize edits and visible submissions by bucket and team/problem pair"
            activitySpec<ActivityReport>(false, dimension)
        }
    }
    get("/timeline") {
        call.activity<Timeline>(contest, progress, active) {
            val filter = call.filters()
            return@activity { timeline(scope(filter)) }
        }
    }.describe {
        operationId = "timeline"
        summary = "Read visible edits, verdict transitions and commentary in contest time"
        activitySpec<Timeline>(false)
    }
}
