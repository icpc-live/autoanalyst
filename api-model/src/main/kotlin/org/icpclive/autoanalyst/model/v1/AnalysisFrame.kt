package org.icpclive.autoanalyst.model.v1

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

@Serializable
sealed interface AnalysisFrame {
    // Only durable events consume positions. A reconnect has its own boundary.
    @Serializable
    @SerialName("sync-complete")
    data class SyncComplete(val throughSequence: Long) : AnalysisFrame

    @Serializable
    sealed interface Event : AnalysisFrame {
        val sequence: Long
    }

    @Serializable
    @SerialName("generation-activated")
    data class Activated(override val sequence: Long, val generation: Long) : Event

    @Serializable
    @SerialName("state")
    data class State(override val sequence: Long, val data: ContestState) : Event

    @Serializable
    @SerialName("contest-head")
    data class Head(override val sequence: Long, val generation: Generation) : Event

    @Serializable
    @SerialName("submission")
    data class Submission(override val sequence: Long, val data: Run) : Event

    @Serializable
    @SerialName("submission-removed")
    data class Removed(override val sequence: Long, val submissionId: String) : Event

    @Serializable
    @SerialName("commentary")
    data class Revision(override val sequence: Long, val data: Commentary) : Event

    @Serializable
    @SerialName("scoreboard")
    data class Standings(
        override val sequence: Long,
        val generation: Long,
        val revision: Long,
        val throughSequence: Long,
        val operation: Invalidation,
    ) : Event

    @Serializable
    @SerialName("edits")
    data class Edits(override val sequence: Long, val batch: EditReceipt, val operation: Invalidation) : Event

    @Serializable
    @SerialName("file-mapping")
    data class Mapping(override val sequence: Long, val teamId: String, val path: String, val operation: Invalidation) : Event

    @Serializable
    @SerialName("workers")
    data class Workers(override val sequence: Long, val operation: Invalidation) : Event
}

@Serializable
enum class Invalidation {
    @SerialName("invalidate")
    INVALIDATE,
}
