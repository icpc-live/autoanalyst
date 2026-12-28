package org.icpclive.autoanalyst.api

import kotlinx.serialization.json.Json
import org.icpclive.autoanalyst.model.v1.SourceArchive
import org.icpclive.autoanalyst.model.v1.SourceStatus
import org.icpclive.autoanalyst.model.v1.SubmissionFiles
import org.jdbi.v3.core.Handle

internal interface ArtifactStore {
    fun put(handle: Handle, contest: String, digest: String, bytes: ByteArray)
    fun get(handle: Handle, contest: String, digest: String): ByteArray
}

internal object PostgresArtifacts : ArtifactStore {
    override fun put(handle: Handle, contest: String, digest: String, bytes: ByteArray) {
        handle.execute("INSERT INTO source_artifact(contest_id,sha256,content) VALUES (?, ?, ?) ON CONFLICT DO NOTHING", contest, digest, bytes)
    }

    override fun get(handle: Handle, contest: String, digest: String): ByteArray = handle.createQuery(
        "SELECT content FROM source_artifact WHERE contest_id=:contest AND sha256=:digest",
    ).bind("contest", contest).bind("digest", digest).map { row, _ -> row.getBytes(1) }.one()
}

internal class SourceStore(
    private val database: Database,
    private val contest: String,
    private val artifacts: ArtifactStore = PostgresArtifacts,
) {
    data class State(val status: SourceStatus, val failures: Int, val archives: List<SourceArchive>)

    private fun state(handle: Handle, id: String) = handle.createQuery(
        "SELECT status,failures,archives FROM submission_source WHERE contest_id=:contest AND submission_id=:id",
    ).bind("contest", contest).bind("id", id).map { row, _ ->
        State(SourceStatus.valueOf(row.getString(1)), row.getInt(2), Json.decodeFromString(row.getString(3)))
    }.findOne().orElse(null)

    suspend fun start(id: String): State = database.transaction { handle ->
        state(handle, id) ?: run {
            // A live reference can precede the first validated generation.
            handle.execute("INSERT INTO contest(id) VALUES (?) ON CONFLICT DO NOTHING", contest)
            handle.execute("INSERT INTO submission_source(contest_id,submission_id,status) VALUES (?, ?, 'DOWNLOADING') ON CONFLICT DO NOTHING", contest, id)
            checkNotNull(state(handle, id))
        }
    }

    suspend fun save(id: String, archives: List<SourceArchive>, bytes: ByteArray, complete: Boolean) = database.transaction { handle ->
        artifacts.put(handle, contest, archives.last().sha256, bytes)
        val status = if (complete) SourceStatus.AVAILABLE else SourceStatus.DOWNLOADING
        check(
            handle.execute(
                "UPDATE submission_source SET status=?, failures=0, archives=CAST(? AS jsonb) WHERE contest_id=? AND submission_id=?",
                status.name,
                Json.encodeToString(archives),
                contest,
                id,
            ) == 1,
        )
    }

    suspend fun fail(id: String, exhausted: Boolean) = database.transaction { handle ->
        val status = if (exhausted) SourceStatus.FAILED else SourceStatus.DOWNLOADING
        handle.execute("UPDATE submission_source SET failures=failures+1, status=? WHERE contest_id=? AND submission_id=?", status.name, contest, id)
    }

    fun retry(handle: Handle, id: String) = handle.execute(
        "UPDATE submission_source SET status='DOWNLOADING', failures=0 WHERE contest_id=? AND submission_id=? AND status='FAILED'",
        contest,
        id,
    ) == 1

    fun files(handle: Handle, id: String, advertised: Boolean): SubmissionFiles {
        val existing = state(handle, id)
        return when {
            existing?.status == SourceStatus.AVAILABLE -> SubmissionFiles(id, existing.status, existing.archives)
            existing?.status == SourceStatus.FAILED -> SubmissionFiles(id, existing.status)
            advertised -> SubmissionFiles(id, SourceStatus.DOWNLOADING)
            else -> SubmissionFiles(id, SourceStatus.UNAVAILABLE)
        }
    }

    fun archive(handle: Handle, digest: String) = artifacts.get(handle, contest, digest)
}
