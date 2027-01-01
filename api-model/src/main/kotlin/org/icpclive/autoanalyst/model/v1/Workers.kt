package org.icpclive.autoanalyst.model.v1

import kotlinx.serialization.Serializable
import kotlin.time.Instant

private val identifier = Regex("[a-zA-Z0-9][a-zA-Z0-9_.-]{0,127}")
private val sha256 = Regex("[0-9a-f]{64}")

fun validWorkerId(id: String) = identifier.matches(id)

@Serializable
data class RuleAssignment(val ruleId: String, val version: String, val configHash: String)

@Serializable
data class WorkerRegistration(
    val workerId: String,
    val registrationId: String,
    val scoreboard: Boolean,
    val rules: List<RuleAssignment>,
    val replaceSessionId: String? = null,
) {
    fun valid() = validWorkerId(workerId) && identifier.matches(registrationId) &&
        (replaceSessionId == null || identifier.matches(replaceSessionId)) &&
        rules.distinctBy { it.ruleId }.size == rules.size &&
        rules.all { identifier.matches(it.ruleId) && identifier.matches(it.version) && sha256.matches(it.configHash) }
}

@Serializable
data class WorkerSession(
    val sessionId: String,
    val workerId: String,
    val scoreboard: Boolean,
    val rules: List<RuleAssignment>,
    val lastHeartbeatAt: Instant,
    val generationId: Long?,
    val receivedThrough: Long,
    val progress: WorkerProgress? = null,
    val heartbeatOverdue: Boolean = false,
)

@Serializable
data class WorkerDirectory(val requiredWorkers: List<String>, val sessions: List<WorkerSession>)

// A transport observation only. This never acknowledges durable work.
@Serializable
data class WorkerHeartbeat(val sessionId: String, val generationId: Long? = null, val receivedThrough: Long = 0)

@Serializable
data class WorkerRelease(val sessionId: String)
