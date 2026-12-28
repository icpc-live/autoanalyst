package org.icpclive.autoanalyst.api

import kotlinx.serialization.json.Json
import org.icpclive.autoanalyst.model.v1.AnalysisFrame
import org.icpclive.autoanalyst.model.v1.Commentary
import org.icpclive.autoanalyst.model.v1.CommentaryContent
import org.icpclive.autoanalyst.model.v1.NoteWrite
import org.jdbi.v3.core.Handle
import java.sql.ResultSet
import kotlin.time.toKotlinInstant

internal class InvalidNote : RuntimeException()
internal class NoteConflict : RuntimeException()
internal class UnknownCommentary : RuntimeException()
internal class ContestNotActive : RuntimeException()

private fun ResultSet.commentary() = Commentary(
    getLong("id"),
    getLong("revision"),
    getTimestamp("recorded_at").toInstant().toKotlinInstant(),
    getTimestamp("entered_feed_at")?.toInstant()?.toKotlinInstant(),
    getString("rule_id"),
    getString("logical_key"),
    getString("author"),
    Json.decodeFromString<CommentaryContent>(getString("content")),
    getBoolean("unverified"),
)

private const val CURRENT = """
    SELECT c.*, r.* FROM commentary c
    JOIN LATERAL (
        SELECT revision, recorded_at, author, content, unverified FROM commentary_revision
        WHERE contest_id = c.contest_id AND commentary_id = c.id ORDER BY revision DESC LIMIT 1
    ) r ON true WHERE c.contest_id = :contest
"""

internal class CommentaryStore(database: Database, contest: String) {
    private val active = ActiveContest(database, contest)

    private suspend fun <T : Any> read(block: ActiveContest.View.() -> T) = active.read(block) ?: throw ContestNotActive()

    suspend fun list(includeRetracted: Boolean = false) = read { commentary().list(includeRetracted) }
    suspend fun get(id: Long) = read { commentary().get(id) }
    suspend fun history(id: Long) = read { commentary().history(id) }
    suspend fun write(id: Long?, request: NoteWrite) = read { commentary().write(id, request) }
}

// All writers acquire this lock after the generation lock, including the
// activation transaction. No event position can pass an uncommitted revision.
internal class CommentaryJournal(private val handle: Handle, private val contest: String, private val active: Boolean, private val view: ActiveContest.View) {
    private fun query(sql: String) = handle.createQuery(sql).bind("contest", contest)

    fun lock() {
        query("SELECT through_sequence FROM commentary_stream WHERE contest_id = :contest FOR UPDATE")
            .mapTo(Long::class.java).one()
    }

    fun list(includeRetracted: Boolean) = query(
        "$CURRENT AND (:include OR r.content->>'retracted' IS DISTINCT FROM 'true') ORDER BY c.id",
    ).bind("include", includeRetracted).map { row, _ -> row.commentary() }.list()

    fun get(id: Long) = query("$CURRENT AND c.id = :id").bind("id", id)
        .map { row, _ -> row.commentary() }.findOne().orElseThrow { UnknownCommentary() }

    fun history(id: Long) = query(
        """
        SELECT c.*, r.* FROM commentary c JOIN commentary_revision r
        ON r.contest_id = c.contest_id AND r.commentary_id = c.id
        WHERE c.contest_id = :contest AND c.id = :id ORDER BY r.revision
        """.trimIndent(),
    ).bind("id", id).map { row, _ -> row.commentary() }.list().ifEmpty { throw UnknownCommentary() }

    fun subject(rule: String, subject: String) = query("$CURRENT AND c.rule_id = :rule AND c.subject = :subject ORDER BY c.id")
        .bind("rule", rule).bind("subject", subject).map { row, _ -> row.commentary() }.list()

    fun create(content: CommentaryContent, author: String?, rule: String? = null, key: String? = null, subject: String? = null): Commentary {
        val id = query(
            """
            INSERT INTO commentary(contest_id, rule_id, logical_key, subject, entered_feed_at)
            VALUES (:contest, :rule, :key, :subject, clock_timestamp())
            ON CONFLICT (contest_id, rule_id, logical_key) DO NOTHING RETURNING id
            """.trimIndent(),
        ).bind("rule", rule).bind("key", key).bind("subject", subject)
            .mapTo(Long::class.java).findOne().orElseThrow { AnalysisConflict() }
        return append(id, 1, content, author, true)
    }

    fun revise(old: Commentary, content: CommentaryContent, author: String?, unverified: Boolean = false): Commentary {
        if (content == old.content && old.unverified == unverified) return old
        // Priority and the iCAT rendering belong only to the internal resource.
        val external = content.copy(priority = old.content.priority, analystMessage = old.content.analystMessage) != old.content
        return append(old.id, old.revision + 1, content, author, external, unverified)
    }

    private fun append(id: Long, revision: Long, content: CommentaryContent, author: String?, external: Boolean, unverified: Boolean = false): Commentary {
        val position = if (external) {
            query("UPDATE commentary_stream SET through_sequence = through_sequence + 1 WHERE contest_id = :contest RETURNING through_sequence")
                .mapTo(Long::class.java).one()
        } else {
            null
        }
        handle.createUpdate(
            """
            INSERT INTO commentary_revision(contest_id, commentary_id, revision, author, content, unverified, external_sequence, external_event)
            VALUES (:contest, :id, :revision, :author, CAST(:content AS jsonb), :unverified, :position, CAST(:event AS jsonb))
            """.trimIndent(),
        ).bind("contest", contest).bind("id", id).bind("revision", revision).bind("author", author)
            .bind("content", Json.encodeToString(content)).bind("unverified", unverified).bind("position", position)
            .bind("event", position?.let { externalEvent(id, content, view.state().contest.phase) }).execute()
        val item = get(id)
        // Staged revisions enter the activation snapshot exactly once.
        if (active) AnalysisJournal(handle, contest).record { AnalysisFrame.Revision(it, item) }
        return item
    }

    fun write(id: Long?, request: NoteWrite): Commentary {
        if (!request.requestId.validText() || request.requestId.length > 128 || !request.author.validText()) throw InvalidNote()
        val note = request.note
        if (note != null && (!note.message.validText() || note.submissionIds.any { !it.validText() })) throw InvalidNote()
        val json = Json.encodeToString(request)
        lock()
        val retry = query(
            """
            SELECT c.*, r.*, (n.target_id IS NOT DISTINCT FROM CAST(:target AS bigint) AND n.request = CAST(:request AS jsonb)) AS identical
            FROM note_request n JOIN commentary c ON c.contest_id = n.contest_id AND c.id = n.commentary_id
            JOIN commentary_revision r ON r.contest_id = n.contest_id AND r.commentary_id = n.commentary_id AND r.revision = n.revision
            WHERE n.contest_id = :contest AND n.request_id = :requestId
            """.trimIndent(),
        ).bind("target", id).bind("request", json).bind("requestId", request.requestId)
            .map { row, _ -> row.getBoolean("identical") to row.commentary() }.findOne().orElse(null)
        if (retry != null) {
            if (!retry.first) throw NoteConflict()
            return retry.second
        }
        if ((id == null) != (request.expectedRevision == null)) throw InvalidNote()
        val old = id?.let { get(it) }
        if (old?.ruleId != null || old?.revision != request.expectedRevision) throw NoteConflict()
        val content = if (note == null) {
            old?.content?.withdrawn() ?: throw InvalidNote()
        } else {
            val metadata = view.state().contest
            if (note.contestTimeMs !in 0..metadata.durationMs || note.submissionIds.distinct().size != note.submissionIds.size ||
                note.submissionIds.any { view.history(it).isEmpty() }
            ) {
                throw InvalidNote()
            }
            CommentaryReferences(metadata).human(note)
        }
        val result = if (old == null) create(content, request.author) else revise(old, content, request.author)
        handle.createUpdate(
            """
            INSERT INTO note_request(contest_id, request_id, target_id, request, commentary_id, revision)
            VALUES (:contest, :requestId, :target, CAST(:request AS jsonb), :id, :revision)
            """.trimIndent(),
        ).bind("contest", contest).bind("requestId", request.requestId).bind("target", id).bind("request", json)
            .bind("id", result.id).bind("revision", result.revision).execute()
        return result
    }
}

private fun String.validText() = isNotBlank() && '\u0000' !in this
