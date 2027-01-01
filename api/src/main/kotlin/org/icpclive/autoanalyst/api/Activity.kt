package org.icpclive.autoanalyst.api

import kotlinx.serialization.json.Json
import org.icpclive.autoanalyst.model.v1.AnalysisFrame
import org.icpclive.autoanalyst.model.v1.ContestUpdate
import org.icpclive.autoanalyst.model.v1.EditBatch
import org.icpclive.autoanalyst.model.v1.EditReceipt
import org.icpclive.autoanalyst.model.v1.Invalidation
import org.icpclive.autoanalyst.model.v1.MappingRevision
import org.icpclive.autoanalyst.model.v1.Observation
import org.icpclive.autoanalyst.model.v1.Phase
import org.icpclive.autoanalyst.model.v1.Run
import org.icpclive.autoanalyst.model.v1.SubmissionRevision
import org.icpclive.autoanalyst.model.v1.Timeline
import org.icpclive.autoanalyst.model.v1.TimelineItem
import kotlin.time.Instant

internal class BatchConflict : Exception()
internal class InvalidActivity : Exception()

private val key = Regex("[A-Za-z0-9_-][A-Za-z0-9._-]{0,127}")

internal fun ActiveContest.View.record(batchId: String, batch: EditBatch): EditReceipt {
    if (!batchId.matches(key) || !batch.source.matches(key) || batch.edits.isEmpty()) throw InvalidActivity()
    val receipt = EditReceipt(batch.source, batchId, batch.edits.size)
    val payload = Json.encodeToString(batch)
    if ("\\u0000" in payload) throw InvalidActivity()
    val inserted = handle.execute(
        """INSERT INTO edit_batch(contest_id, source, batch_id, payload)
            VALUES (?, ?, ?, CAST(? AS jsonb)) ON CONFLICT DO NOTHING""",
        contest,
        batch.source,
        batchId,
        payload,
    )
    if (inserted == 0) {
        val same = handle.createQuery("SELECT payload = CAST(:payload AS jsonb) FROM edit_batch WHERE contest_id=:contest AND source=:source AND batch_id=:batch")
            .bind("payload", payload).bind("contest", contest).bind("source", batch.source).bind("batch", batchId).mapTo(Boolean::class.java).one()
        if (!same) throw BatchConflict()
        return receipt
    }
    val metadata = state().contest
    val identities = mutableSetOf<Pair<String, String>>()
    for (edit in batch.edits) {
        if (edit.modifiedAt.epochSeconds !in -9007199254740L..9007199254740L) throw InvalidActivity()
        if (edit.path.isBlank() || edit.path.split('/').any { it.isEmpty() || it == "." || it == ".." } || '\\' in edit.path ||
            edit.fileSizeBytes !in 0L..9007199254740991L || minOf(edit.lineCount, edit.linesAdded, edit.linesRemoved) < 0 ||
            !identities.add(edit.teamId to edit.path) || metadata.teams.none { it.id == edit.teamId } ||
            (edit.inferredProblemId != null && metadata.problems.none { it.id == edit.inferredProblemId })
        ) {
            throw InvalidActivity()
        }
    }
    AnalysisJournal(handle, contest).record { AnalysisFrame.Edits(it, receipt, Invalidation.INVALIDATE) }
    return receipt
}

internal data class TimelineFilter(val teamId: String?, val problemId: String?, val from: Long, val until: Long, val withdrawn: Boolean, val groupId: String? = null, val members: Set<String>? = null, val path: String? = null) {
    fun matches(team: String, problem: String?) = (members == null || team in members) && (teamId == null || teamId == team) && (problemId == null || problemId == problem)
}

internal fun ActiveContest.View.scope(filter: TimelineFilter): TimelineFilter {
    if (filter.groupId == null) return filter
    val members = state().contest.teams.filter { filter.groupId in it.groupIds }.map { it.id }.toSet()
    return filter.copy(members = members)
}

internal fun ActiveContest.View.observations(filter: TimelineFilter, decisions: Map<Pair<String, String>, List<MappingRevision>> = mappings()): List<TimelineItem> {
    val metadata = state().contest
    val items = mutableListOf<TimelineItem>()
    val start = when (val phase = metadata.phase) {
        is Phase.Before -> phase.scheduledStartAt
        is Phase.Running -> phase.startedAt
        is Phase.Over -> phase.startedAt
        is Phase.Finalized -> phase.startedAt
    }
    val teams = metadata.teams.map { it.id }.toSet()
    val problems = metadata.problems.map { it.id }.toSet()
    if (start != null) {
        handle.createQuery("SELECT batch_id,payload,recorded_at FROM edit_batch WHERE contest_id=:contest")
            .bind("contest", contest).map { row, _ ->
                Triple(row.getString(1), Json.decodeFromString<EditBatch>(row.getString(2)), Instant.fromEpochMilliseconds(row.getTimestamp(3).time))
            }.forEach { (id, batch, recorded) ->
                batch.edits.forEachIndexed { index, edit ->
                    if (edit.teamId !in teams || (filter.path != null && edit.path != filter.path)) return@forEachIndexed
                    val time = (edit.modifiedAt - start).inWholeMilliseconds
                    if (time !in filter.from until filter.until) return@forEachIndexed
                    val attribution = decisions[edit.teamId to edit.path].orEmpty().resolve(edit, time)
                    if (attribution.problemId != null && attribution.problemId !in problems) return@forEachIndexed
                    if (filter.matches(edit.teamId, attribution.problemId)) {
                        items.add(TimelineItem("edit:${batch.source}:$id:$index", time, recorded, observation = Observation(batch.source, id, edit, batch.gitTag, attribution)))
                    }
                }
            }
    }
    return items
}

internal fun ActiveContest.View.timeline(filter: TimelineFilter): Timeline {
    val generation = state().generation
    val items = observations(filter).toMutableList()
    val visible = visibleRun()
    val current = submissions().map { it.id }.toSet()
    handle.createQuery(
        """SELECT sequence,payload,recorded_at FROM generation_event
 WHERE contest_id=:contest AND generation_id=:generation AND sequence<=:head AND submission_id IS NOT NULL""",
    )
        .bind("contest", contest).bind("generation", generation.id).bind("head", generation.throughSequence)
        .map { row, _ -> Triple(row.getLong(1), Json.decodeFromString<ContestUpdate>(row.getString(2)) as Run, Instant.fromEpochMilliseconds(row.getTimestamp(3).time)) }
        .forEach { (seq, run, recorded) ->
            if (run.id in current && visible(run) && filter.matches(run.teamId, run.problemId)) {
                items.add(TimelineItem("submission:${generation.id}:$seq", run.testedTimeMs ?: run.contestTimeMs, recorded, submission = SubmissionRevision(seq, run)))
            }
        }
    for (item in commentary().list(filter.withdrawn)) {
        val c = item.content
        if (filter.members != null && c.teamIds.none { it in filter.members }) continue
        if ((filter.teamId == null || filter.teamId in c.teamIds) && (filter.problemId == null || filter.problemId in c.problemIds)) {
            items.add(TimelineItem("commentary:${item.id}", c.contestTimeMs, item.recordedAt, commentary = item))
        }
    }
    return Timeline(generation.id, items.filter { it.contestTimeMs in filter.from until filter.until }.sortedWith(compareBy({ it.contestTimeMs }, { it.submission?.sequence }, { it.id })))
}
