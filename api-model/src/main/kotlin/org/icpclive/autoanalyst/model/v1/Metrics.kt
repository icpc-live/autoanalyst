package org.icpclive.autoanalyst.model.v1

import kotlinx.serialization.Serializable

@Serializable
data class EditPage(val generationId: Long, val items: List<TimelineItem>, val nextOffset: Int?)

@Serializable
data class ActivityCounts(
    val activeTeams: Int,
    val edits: Int,
    val linesAdded: Long,
    val linesRemoved: Long,
    val submissions: Int,
    val accepted: Int,
    val rejected: Int,
    val pending: Int,
    val latestEditMs: Long?,
)

@Serializable
data class ActivityBucket(val startMs: Long, val counts: ActivityCounts, val teamIds: List<String>, val submissionIds: List<String>)

@Serializable
data class ActivityCell(val teamId: String, val problemId: String?, val counts: ActivityCounts, val latestUnsolved: Boolean)

@Serializable
data class ActivityReport(
    val generationId: Long,
    val bucketMs: Long,
    val totals: ActivityCounts,
    val buckets: List<ActivityBucket>,
    val cells: List<ActivityCell>,
)
