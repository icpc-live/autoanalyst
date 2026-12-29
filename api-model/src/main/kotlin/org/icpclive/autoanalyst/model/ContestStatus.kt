package org.icpclive.autoanalyst.model

import kotlinx.serialization.Serializable
import org.icpclive.autoanalyst.model.v1.Generation
import kotlin.time.Instant

@Serializable
data class ContestStatus(
    val contestId: String,
    val databaseAvailable: Boolean,
    val synchronization: SynchronizationStatus? = null,
    val activeGenerationId: Long? = null,
    val stagedGeneration: Generation? = null,
    val historyRestricted: Boolean = false,
    val operations: OperationsStatus? = null,
    val release: ApiRelease? = null,
)

@Serializable
data class ApiRelease(val application: String, val configuration: String, val liveV3: String)

@Serializable
data class OperationsStatus(
    val activeThrough: Long?,
    val scoreboardRevision: Long?,
    val scoredThrough: Long?,
    val downloadingSources: Long,
    val failedSources: Long,
    val artifactBytes: Long,
    val latestBatch: String?,
    val latestBatchAt: Instant?,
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
    val lastUpdateAt: Instant? = null,
    val lastSuccessfulCheckAt: Instant? = null,
)

@Serializable
data class ApiError(
    val code: String,
    val message: String,
)
