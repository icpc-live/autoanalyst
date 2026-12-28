package org.icpclive.autoanalyst.model

import kotlinx.serialization.Serializable
import org.icpclive.autoanalyst.model.v1.Generation

@Serializable
data class ContestStatus(
    val contestId: String,
    val databaseAvailable: Boolean,
    val synchronization: SynchronizationStatus? = null,
    val activeGenerationId: Long? = null,
    val stagedGeneration: Generation? = null,
    val historyRestricted: Boolean = false,
)

@Serializable
data class SynchronizationStatus(
    val phase: String,
    val elapsedMs: Long,
    val discrepancies: Int,
    val sample: List<String>,
    val persistent: Int,
    val requestFailed: Boolean,
    val discrepancyAgeMs: Long?,
)

@Serializable
data class ApiError(
    val code: String,
    val message: String,
)
