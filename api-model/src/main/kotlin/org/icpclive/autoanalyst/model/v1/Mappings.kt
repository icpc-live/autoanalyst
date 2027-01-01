package org.icpclive.autoanalyst.model.v1

import kotlinx.serialization.Serializable
import kotlin.time.Instant

@Serializable
enum class MappingAction { INFER, ASSIGN, IGNORE, CLEAR }

@Serializable
data class MappingWrite(
    val teamId: String,
    val path: String,
    val action: MappingAction,
    val problemId: String? = null,
    val fromMs: Long? = null,
    val untilMs: Long? = null,
    val author: String? = null,
    val method: String? = null,
    val algorithmVersion: String? = null,
    val configHash: String? = null,
    val evidence: List<String> = emptyList(),
)

@Serializable
data class MappingRevision(val requestId: String, val revision: Long, val recordedAt: Instant, val decision: MappingWrite)

@Serializable
data class Attribution(val problemId: String?, val inferredProblemId: String?, val manual: MappingAction?, val ignored: Boolean)

@Serializable
data class FileView(
    val teamId: String,
    val path: String,
    val latest: TimelineItem,
    val attribution: Attribution,
    val inferences: List<MappingRevision>,
    val overrides: List<MappingRevision>,
)

@Serializable
data class FileDirectory(val generationId: Long, val files: List<FileView>)
