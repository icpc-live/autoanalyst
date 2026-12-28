package org.icpclive.autoanalyst.model.v1

import kotlinx.serialization.Serializable

@Serializable
data class ContestState(val generation: Generation, val contest: ContestMetadata)

@Serializable
data class SubmissionRevision(val sequence: Long, val submission: Run)
