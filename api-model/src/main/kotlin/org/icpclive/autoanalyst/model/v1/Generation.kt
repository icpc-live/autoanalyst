package org.icpclive.autoanalyst.model.v1

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

@Serializable
data class Generation(
    val id: Long,
    val state: GenerationState,
    val throughSequence: Long,
    val boundarySequence: Long,
    val bufferedCount: Long = 0,
)

@Serializable
enum class GenerationState {
    @SerialName("staged")
    STAGED,

    @SerialName("active")
    ACTIVE,

    @SerialName("retired")
    RETIRED,

    @SerialName("aborted")
    ABORTED,
}

@Serializable
sealed interface WorkerFrame {
    @Serializable
    @SerialName("update")
    data class Update(val sequence: Long, val data: ContestUpdate) : WorkerFrame

    @Serializable
    @SerialName("sync-complete")
    data class SyncComplete(val throughSequence: Long, val boundarySequence: Long = throughSequence) : WorkerFrame
}
