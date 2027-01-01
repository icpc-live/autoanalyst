package org.icpclive.autoanalyst.api

import org.icpclive.autoanalyst.model.v1.ActivityBucket
import org.icpclive.autoanalyst.model.v1.ActivityCell
import org.icpclive.autoanalyst.model.v1.ActivityCounts
import org.icpclive.autoanalyst.model.v1.ActivityReport
import org.icpclive.autoanalyst.model.v1.Edit
import org.icpclive.autoanalyst.model.v1.EditPage
import org.icpclive.autoanalyst.model.v1.Result
import org.icpclive.autoanalyst.model.v1.Run

internal fun ActiveContest.View.edits(filter: TimelineFilter, offset: Long, limit: Long): EditPage {
    if (offset !in 0L..Int.MAX_VALUE.toLong() || limit !in 1L..1000L) throw InvalidActivity()
    val items = observations(filter).sortedWith(compareBy({ it.contestTimeMs }, { it.id }))
    val page = items.drop(offset.toInt()).take(limit.toInt())
    val next = offset.toInt() + page.size
    return EditPage(state().generation.id, page, next.takeIf { it < items.size })
}

private data class Sample(val time: Long, val team: String, val problem: String?, val edit: Edit? = null, val submission: Run? = null)
private fun List<Sample>.editingTeams() = filter { it.edit != null }.map { it.team }.distinct().sorted()

private fun List<Sample>.counts(): ActivityCounts {
    val edits = mapNotNull { it.edit }
    val runs = mapNotNull { it.submission }
    val pending = runs.count { it.result is Result.Pending }
    val accepted = runs.count { run ->
        when (val result = run.result) {
            is Result.Icpc -> result.verdict.accepted
            is Result.Ioi -> result.wrongVerdict == null
            is Result.Pending -> false
        }
    }
    return ActivityCounts(editingTeams().size, edits.size, edits.sumOf { it.linesAdded.toLong() }, edits.sumOf { it.linesRemoved.toLong() }, runs.size, accepted, runs.size - accepted - pending, pending, filter { it.edit != null }.maxOfOrNull { it.time })
}

// Use one current visible run per submission. Verdict transitions belong to the timeline.
internal fun ActiveContest.View.activity(filter: TimelineFilter, width: Long): ActivityReport {
    if (width !in 1000L..9007199254740991L) throw InvalidActivity()
    val data = buildList {
        for (item in observations(filter)) {
            val observation = requireNotNull(item.observation)
            val attribution = requireNotNull(observation.attribution)
            if (!attribution.ignored) add(Sample(item.contestTimeMs, observation.edit.teamId, attribution.problemId, edit = observation.edit))
        }
        for (run in submissions()) {
            if (filter.matches(run.teamId, run.problemId) && run.contestTimeMs in filter.from until filter.until) {
                add(Sample(run.contestTimeMs, run.teamId, run.problemId, submission = run))
            }
        }
    }
    val buckets = data.groupBy { Math.floorDiv(it.time, width) * width }.toSortedMap().map { (start, items) ->
        ActivityBucket(start, items.counts(), items.editingTeams(), items.mapNotNull { it.submission?.id })
    }
    val totals = data.groupBy { it.team to it.problem }.mapValues { it.value.counts() }
    val recent = totals.entries.filter { it.key.second != null && it.value.accepted == 0 && it.value.latestEditMs != null }
        .groupBy { it.key.first }.mapValues { (_, rows) -> rows.maxOf { requireNotNull(it.value.latestEditMs) } }
    val cells = totals.map { (key, counts) ->
        val latest = key.second != null && counts.accepted == 0 && counts.latestEditMs != null && recent[key.first] == counts.latestEditMs
        ActivityCell(key.first, key.second, counts, latest)
    }.sortedWith(compareBy({ it.teamId }, { it.problemId }))
    return ActivityReport(state().generation.id, width, data.counts(), buckets, cells)
}
