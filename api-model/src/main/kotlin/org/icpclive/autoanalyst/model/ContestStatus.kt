package org.icpclive.autoanalyst.model

import kotlinx.serialization.Serializable

@Serializable
data class ContestStatus(
    val contestId: String,
    val databaseAvailable: Boolean,
)

@Serializable
data class ApiError(
    val code: String,
    val message: String,
)
