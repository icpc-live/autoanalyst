package org.icpclive.autoanalyst.api

import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.server.response.header
import io.ktor.server.response.respond
import io.ktor.server.response.respondText
import io.ktor.server.routing.Route
import io.ktor.server.routing.get
import io.ktor.server.routing.route

internal fun Route.externalRoutes(feed: ExternalCommentary, progress: Progress) {
    route("/api/contests/contest") {
        get("/commentary") {
            if (!progress.historyReady || feed.head() == null) return@get call.respond(HttpStatusCode.ServiceUnavailable)
            call.response.header("Cache-Control", "no-store")
            call.respondText(feed.current().joinToString(",", "[", "]"), ContentType.Application.Json)
        }
        get("/commentary/{id}") {
            if (!progress.historyReady || feed.head() == null) return@get call.respond(HttpStatusCode.ServiceUnavailable)
            val raw = call.pathParameters["id"]
            val id = raw?.toLongOrNull()?.takeIf { it > 0 && it.toString() == raw } ?: return@get call.respond(HttpStatusCode.NotFound)
            val item = feed.current(id).singleOrNull() ?: return@get call.respond(HttpStatusCode.NotFound)
            call.response.header("Cache-Control", "no-store")
            call.respondText(item, ContentType.Application.Json)
        }
        get("/event-feed") {
            val boundary = if (progress.historyReady) feed.head() else null
            if (boundary == null) return@get call.respond(HttpStatusCode.ServiceUnavailable)
            val tokens = call.request.queryParameters.getAll("since_token")
            val after = if (tokens == null) 0L else tokens.singleOrNull()?.takeUnless { '\u0000' in it }?.let { feed.position(it) }
            if (after == null || after > boundary) return@get call.respond(HttpStatusCode.BadRequest)
            call.respondFeed(feed, progress, after, boundary)
        }
    }
}
