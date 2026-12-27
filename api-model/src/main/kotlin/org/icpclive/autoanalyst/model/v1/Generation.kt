package org.icpclive.autoanalyst.model.v1

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

@Serializable
data class Generation(val id: Long, val state: GenerationState, val throughSequence: Long)

@Serializable
enum class GenerationState {
    @SerialName("staged")
    STAGED,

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
    data class SyncComplete(val throughSequence: Long) : WorkerFrame
}
