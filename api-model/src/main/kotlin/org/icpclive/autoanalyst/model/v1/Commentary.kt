package org.icpclive.autoanalyst.model.v1

import kotlinx.serialization.Serializable
import kotlin.time.Instant

@Serializable
data class AnalystNote(
    val message: String,
    val contestTimeMs: Long,
    val submissionIds: List<String> = emptyList(),
    val priority: CommentaryPriority = CommentaryPriority.NORMAL,
)

// A null note explicitly retracts an existing revision. Omission is invalid.
@Serializable
data class NoteWrite(val requestId: String, val author: String, val note: AnalystNote?, val expectedRevision: Long? = null)

@Serializable
data class CommentaryContent(
    val message: String,
    val analystMessage: String,
    val contestTimeMs: Long,
    val teamIds: List<String>,
    val problemIds: List<String>,
    val submissionIds: List<String>,
    val priority: CommentaryPriority,
    val tags: List<String>,
    val retracted: Boolean = false,
)

@Serializable
data class Commentary(
    val id: Long,
    val revision: Long,
    val recordedAt: Instant,
    val enteredFeedAt: Instant?,
    val ruleId: String?,
    val logicalKey: String?,
    val author: String?,
    val content: CommentaryContent,
    val unverified: Boolean = false,
)
