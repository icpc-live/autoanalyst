package org.icpclive.autoanalyst.model.v1

import kotlinx.serialization.Serializable
import kotlin.time.Instant

@Serializable
data class Edit(
    val teamId: String,
    val path: String,
    val modifiedAt: Instant,
    val fileSizeBytes: Long,
    val lineCount: Int,
    val linesAdded: Int,
    val linesRemoved: Int,
    val languageId: String? = null,
    val inferredProblemId: String? = null,
    val blobId: String? = null,
    val autosavedAt: Instant? = null,
    val deleted: Boolean = false,
)

@Serializable
data class EditBatch(val source: String, val capturedAt: Instant, val edits: List<Edit>, val gitTag: String? = null)

@Serializable
data class EditReceipt(val source: String, val batchId: String, val count: Int)

@Serializable
data class Observation(val source: String, val batchId: String, val edit: Edit, val gitTag: String? = null, val attribution: Attribution? = null)

@Serializable
data class TimelineItem(
    val id: String,
    val contestTimeMs: Long,
    val recordedAt: Instant,
    val observation: Observation? = null,
    val submission: SubmissionRevision? = null,
    val commentary: Commentary? = null,
)

@Serializable
data class Timeline(val generationId: Long, val items: List<TimelineItem>)
