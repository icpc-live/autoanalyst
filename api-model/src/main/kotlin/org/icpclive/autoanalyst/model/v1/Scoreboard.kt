package org.icpclive.autoanalyst.model.v1

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlin.time.Instant

@Serializable
data class Scoreboard(
    val generationId: Long,
    val throughSequence: Long,
    val revision: Long,
    val generatedAt: Instant,
    val contestTimeMs: Long,
    val scoring: Scoring,
    val rows: List<Standing>,
)

@Serializable
data class Standing(
    val teamId: String,
    val rank: Int,
    val score: Double,
    val penaltyMs: Long,
    val problems: List<ProblemScore>,
)

@Serializable
sealed interface ProblemScore {
    val problemId: String
    val pendingAttempts: Int
    val lastSubmitTimeMs: Long?

    @Serializable
    @SerialName("icpc")
    data class Icpc(
        override val problemId: String,
        override val pendingAttempts: Int,
        override val lastSubmitTimeMs: Long?,
        val wrongAttempts: Int,
        val solved: Boolean,
        val firstToSolve: Boolean,
        val potential: Potential?,
    ) : ProblemScore

    @Serializable
    @SerialName("ioi")
    data class Ioi(
        override val problemId: String,
        override val pendingAttempts: Int,
        override val lastSubmitTimeMs: Long?,
        val totalAttempts: Int,
        val score: Double?,
        val firstBest: Boolean,
    ) : ProblemScore
}

@Serializable
data class Potential(val rank: Int, val marginMs: Long?)

@Serializable
data class ScoreboardWrite(val workerId: String, val sessionId: String, val snapshot: Scoreboard)

@Serializable
data class ScoreboardReceipt(val revision: Long, val throughSequence: Long)
