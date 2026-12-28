package org.icpclive.autoanalyst.api

import kotlinx.serialization.json.Json
import org.icpclive.autoanalyst.model.v1.AnalysisFrame
import org.icpclive.autoanalyst.model.v1.Attribution
import org.icpclive.autoanalyst.model.v1.Edit
import org.icpclive.autoanalyst.model.v1.FileDirectory
import org.icpclive.autoanalyst.model.v1.FileView
import org.icpclive.autoanalyst.model.v1.Invalidation
import org.icpclive.autoanalyst.model.v1.MappingAction
import org.icpclive.autoanalyst.model.v1.MappingRevision
import org.icpclive.autoanalyst.model.v1.MappingWrite
import java.sql.ResultSet
import kotlin.time.Instant

internal class MappingConflict : Exception()

private fun ResultSet.mapping() = MappingRevision(getString("request_id"), getLong("revision"), Instant.fromEpochMilliseconds(getTimestamp("recorded_at").time), Json.decodeFromString(getString("decision")))

internal fun ActiveContest.View.decide(id: String, write: MappingWrite): MappingRevision {
    if (!id.matches(Regex("[A-Za-z0-9_-][A-Za-z0-9._-]{0,127}"))) throw InvalidActivity()
    // Serialize revision allocation and publication with other contest writers.
    handle.createQuery("SELECT through_sequence FROM analysis_stream WHERE contest_id = :contest FOR UPDATE")
        .bind("contest", contest).mapTo(Long::class.java).one()
    val previous = handle.createQuery("SELECT * FROM file_mapping WHERE contest_id=:contest AND request_id=:id")
        .bind("contest", contest).bind("id", id).map { row, _ -> row.mapping() }.findOne().orElse(null)
    if (previous != null) {
        if (previous.decision != write) throw MappingConflict()
        return previous
    }
    val metadata = state().contest
    val content = Json.encodeToString(write)
    if ("\\u0000" in content || metadata.teams.none { it.id == write.teamId }) throw InvalidActivity()
    if (write.problemId != null && metadata.problems.none { it.id == write.problemId }) throw InvalidActivity()
    if ((write.fromMs ?: Long.MIN_VALUE) >= (write.untilMs ?: Long.MAX_VALUE)) throw InvalidActivity()
    if (listOfNotNull(write.fromMs, write.untilMs).any { it !in -9007199254740991L..9007199254740991L }) throw InvalidActivity()
    if (write.action == MappingAction.INFER) {
        if (write.method.isNullOrBlank() || write.algorithmVersion.isNullOrBlank() || write.configHash.isNullOrBlank() || write.evidence.isEmpty()) throw InvalidActivity()
    } else {
        if (write.author.isNullOrBlank() || ((write.action == MappingAction.ASSIGN) != (write.problemId != null))) throw InvalidActivity()
    }
    val file = Json.encodeToString(listOf(mapOf("teamId" to write.teamId, "path" to write.path)))
    val known = handle.createQuery("SELECT EXISTS(SELECT 1 FROM edit_batch WHERE contest_id=:contest AND payload->'edits' @> CAST(:file AS jsonb))")
        .bind("contest", contest).bind("file", file).mapTo(Boolean::class.java).one()
    if (!known) throw InvalidActivity()
    val saved = handle.createQuery("INSERT INTO file_mapping(contest_id,request_id,decision) VALUES(:contest,:id,CAST(:decision AS jsonb)) RETURNING *")
        .bind("contest", contest).bind("id", id).bind("decision", content).map { row, _ -> row.mapping() }.one()
    AnalysisJournal(handle, contest).record { AnalysisFrame.Mapping(it, write.teamId, write.path, Invalidation.INVALIDATE) }
    return saved
}

internal fun ActiveContest.View.mappings() = handle.createQuery("SELECT * FROM file_mapping WHERE contest_id=:contest ORDER BY revision")
    .bind("contest", contest).map { row, _ -> row.mapping() }.list().groupBy { it.decision.teamId to it.decision.path }

internal fun List<MappingRevision>.resolve(edit: Edit, time: Long): Attribution {
    fun latest(inference: Boolean) = lastOrNull {
        val decision = it.decision
        (decision.action == MappingAction.INFER) == inference && time >= (decision.fromMs ?: Long.MIN_VALUE) && time < (decision.untilMs ?: Long.MAX_VALUE)
    }?.decision
    val guess = latest(true)
    val inferred = if (guess != null) guess.problemId else edit.inferredProblemId
    val manual = latest(false)
    val effective = when (manual?.action) {
        MappingAction.IGNORE -> null
        MappingAction.ASSIGN -> manual.problemId
        else -> inferred
    }
    return Attribution(effective, inferred, manual?.action?.takeUnless { it == MappingAction.CLEAR }, manual?.action == MappingAction.IGNORE)
}

internal fun ActiveContest.View.files(filter: TimelineFilter, at: Long?, unclassified: Boolean, overridden: Boolean): FileDirectory {
    val decisions = mappings()
    val files = observations(filter.copy(problemId = null), decisions)
        .groupBy {
            val edit = requireNotNull(it.observation).edit
            edit.teamId to edit.path
        }
        .mapNotNull { (key, items) ->
            val latest = items.maxWith(compareBy({ it.contestTimeMs }, { it.recordedAt }, { it.id }))
            val edit = requireNotNull(latest.observation).edit
            val history = decisions[key].orEmpty()
            val attribution = history.resolve(edit, at ?: latest.contestTimeMs)
            if (unclassified && (attribution.problemId != null || attribution.ignored)) return@mapNotNull null
            if (overridden && attribution.manual == null) return@mapNotNull null
            if (filter.problemId != null && filter.problemId != attribution.problemId) return@mapNotNull null
            val (inferences, overrides) = history.partition { it.decision.action == MappingAction.INFER }
            FileView(edit.teamId, edit.path, latest, attribution, inferences, overrides)
        }.sortedWith(compareBy({ it.teamId }, { it.path }))
    return FileDirectory(state().generation.id, files)
}
