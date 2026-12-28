package org.icpclive.autoanalyst.model.v1

import kotlinx.serialization.Serializable

@Serializable
enum class SourceStatus { AVAILABLE, DOWNLOADING, FAILED, UNAVAILABLE }

@Serializable
data class SubmissionFiles(val submissionId: String, val status: SourceStatus, val archives: List<SourceArchive> = emptyList())

@Serializable
data class SourceArchive(val sha256: String, val sizeBytes: Int, val files: List<SourceFile>)

@Serializable
data class SourceFile(val name: String, val sha256: String, val sizeBytes: Int)
