package org.icpclive.autoanalyst.api

import io.ktor.http.ContentType
import io.ktor.server.response.header
import io.ktor.server.response.respondBytesWriter
import io.ktor.server.routing.RoutingCall
import io.ktor.utils.io.writeStringUtf8
import kotlinx.coroutines.delay
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource

private const val PAGE_SIZE = 128

internal suspend fun RoutingCall.respondFeed(feed: DurableFeed, progress: Progress, after: Long, boundary: Long) {
    response.header("Cache-Control", "no-store")
    response.header("X-Accel-Buffering", "no")
    respondBytesWriter(contentType = ContentType("application", "x-ndjson")) {
        feed.stream(after, boundary) { page ->
            check(progress.historyReady) { "Feed suspended" }
            writeStringUtf8(page)
            flush()
        }
    }
}

// Both journals are contiguous, but their cursors and replay protocols are independent.
internal abstract class DurableFeed(
    protected val database: Database,
    protected val contest: String,
    private val headSql: String,
    private val pageSql: String,
) {
    protected abstract fun replayEnd(boundary: Long): String

    suspend fun head(): Long? = database.transaction { handle ->
        handle.createQuery(headSql).bind("contest", contest).mapTo(Long::class.javaObjectType).findOne().orElse(null)
    }

    private suspend fun page(after: Long, through: Long) = database.transaction { handle ->
        val rows = handle.createQuery(pageSql).bind("contest", contest).bind("after", after).bind("through", through).bind("limit", PAGE_SIZE)
            .map { row, _ -> row.getLong(1) to row.getString(2) }.list()
        check(rows.size.toLong() == minOf(through - after, PAGE_SIZE.toLong())) { "Missing feed history" }
        rows.forEachIndexed { index, row -> check(row.first == after + index + 1) { "Feed sequence gap" } }
        rows
    }

    // A page owns a short read transaction. Never hold a connection while
    // waiting for a socket, an idle contest, or the next batch of changes.
    suspend fun stream(after: Long, boundary: Long, send: suspend (String) -> Unit) {
        var cursor = after
        suspend fun drain(through: Long) {
            check(through >= cursor) { "Feed cursor moved backwards" }
            while (cursor < through) {
                val rows = page(cursor, through)
                send(rows.joinToString(separator = "") { it.second + "\n" })
                cursor = rows.last().first
            }
        }
        drain(boundary)
        send(replayEnd(boundary) + "\n")
        var idle = TimeSource.Monotonic.markNow()
        while (true) {
            val through = checkNotNull(head())
            if (through == cursor) {
                if (idle.elapsedNow() >= 10.seconds) {
                    send("\n")
                    idle = TimeSource.Monotonic.markNow()
                }
                delay(250)
            } else {
                drain(through)
                idle = TimeSource.Monotonic.markNow()
            }
        }
    }
}
