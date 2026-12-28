package org.icpclive.autoanalyst.api

import kotlinx.serialization.json.Json
import org.icpclive.autoanalyst.model.v1.CommentaryContent
import org.icpclive.autoanalyst.model.v1.CommentaryPriority
import org.icpclive.autoanalyst.model.v1.Phase
import org.icpclive.clics.FeedVersion
import org.icpclive.clics.clicsEventsSerializersModule
import org.icpclive.clics.events.CommentaryEvent
import org.icpclive.clics.events.Event
import org.icpclive.clics.events.EventToken
import org.icpclive.clics.objects.Commentary
import java.util.UUID
import kotlin.time.Clock
import kotlin.time.Duration.Companion.milliseconds

private val clics = Json {
    serializersModule = clicsEventsSerializersModule(FeedVersion.`2023_06`, tokenPrefix = "")
}

// Capture the public projection once. Replaying it must not depend on current
// metadata, newer internal-only edits, or a later serializer version.
internal fun externalEvent(id: Long, content: CommentaryContent, phase: Phase): String {
    val start = when (phase) {
        is Phase.Before -> null
        is Phase.Running -> phase.startedAt
        is Phase.Over -> phase.startedAt
        is Phase.Finalized -> phase.startedAt
    }
    val offset = content.contestTimeMs.milliseconds
    val importance = when {
        content.priority == CommentaryPriority.BREAKING -> "breaking"
        "human" in content.tags -> "analystmessage"
        content.priority == CommentaryPriority.LOW -> "whatever"
        else -> "normal"
    }
    val data = Commentary(
        id = id.toString(),
        time = start?.plus(offset) ?: Clock.System.now(),
        contestTime = offset,
        message = content.message,
        teamIds = content.teamIds,
        problemIds = content.problemIds,
        submissionIds = content.submissionIds,
        tags = content.tags + "importance-$importance",
    )
    return clics.encodeToString<Event>(CommentaryEvent(data.id, EventToken(UUID.randomUUID().toString()), data))
}

internal class ExternalCommentary(database: Database, contest: String) :
    DurableFeed(
        database,
        contest,
        "SELECT through_sequence FROM commentary_stream WHERE contest_id = :contest",
        """
        SELECT external_sequence, external_event FROM commentary_revision
        WHERE contest_id = :contest AND external_sequence > :after AND external_sequence <= :through
        ORDER BY external_sequence LIMIT :limit
        """.trimIndent(),
    ) {
    // Only a blank keepalive is allowed on the CLICS stream.
    override fun replayEnd(boundary: Long) = ""

    suspend fun position(token: String): Long? = database.transaction { handle ->
        handle.createQuery(
            """
            SELECT external_sequence FROM commentary_revision
            WHERE contest_id = :contest AND external_sequence IS NOT NULL AND external_event->>'token' = :token
            """.trimIndent(),
        ).bind("contest", contest).bind("token", token).mapTo(Long::class.javaObjectType).findOne().orElse(null)
    }

    suspend fun current(id: Long? = null): List<String> = database.transaction { handle ->
        handle.createQuery(
            """
            SELECT DISTINCT ON (commentary_id) external_event->'data' FROM commentary_revision
            WHERE contest_id = :contest AND external_sequence IS NOT NULL
              AND (CAST(:id AS bigint) IS NULL OR commentary_id = :id)
            ORDER BY commentary_id, revision DESC
            """.trimIndent(),
        ).bind("contest", contest).bind("id", id).mapTo(String::class.java).list()
    }
}
