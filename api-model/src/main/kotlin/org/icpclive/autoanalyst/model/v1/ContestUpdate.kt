package org.icpclive.autoanalyst.model.v1

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlin.time.Instant

/** The scoring and analysis projection. IDs are opaque, even when a source uses numbers. */
@Serializable
sealed interface ContestUpdate

@Serializable
@SerialName("contest.v1")
data class ContestMetadata(
    val name: String,
    val phase: Phase,
    val scoring: Scoring,
    val durationMs: Long,
    val freezeTimeMs: Long?,
    val problems: List<Problem>,
    val teams: List<Team>,
    val groups: List<Group>,
    val organizations: List<Organization>,
    val languages: List<Language>,
    val penaltyRounding: PenaltyRounding,
    val penaltyPerWrongAttemptMs: Long,
    val showTeamsWithoutSubmissions: Boolean,
    val mainScoreboardGroupId: String?,
    val emulationSpeed: Double,
    val supportsFinalization: Boolean,
) : ContestUpdate

@Serializable
sealed interface Phase {
    @Serializable
    @SerialName("before")
    data class Before(val holdTimeMs: Long?, val scheduledStartAt: Instant?) : Phase

    @Serializable
    @SerialName("running")
    data class Running(val startedAt: Instant, val frozenAt: Instant?, val isFake: Boolean) : Phase

    @Serializable
    @SerialName("over")
    data class Over(val startedAt: Instant, val finishedAt: Instant, val frozenAt: Instant?) : Phase

    @Serializable
    @SerialName("finalized")
    data class Finalized(val startedAt: Instant, val finishedAt: Instant, val finalizedAt: Instant, val frozenAt: Instant?) : Phase
}

@Serializable
enum class Scoring { ICPC, IOI }

@Serializable
enum class PenaltyRounding {
    EACH_SUBMISSION_DOWN_TO_MINUTE,
    EACH_SUBMISSION_UP_TO_MINUTE,
    SUM_DOWN_TO_MINUTE,
    SUM_IN_SECONDS,
    LAST,
    ZERO,
}

@Serializable
data class Problem(
    val id: String,
    val label: String,
    val name: String,
    val ordinal: Int,
    val minScore: Double?,
    val maxScore: Double?,
    val color: String?,
    val scoreMerge: ScoreMerge?,
    val isHidden: Boolean,
    val weight: Int,
    val firstToSolve: FirstToSolve,
)

@Serializable
enum class ScoreMerge { MAX_PER_GROUP, MAX_TOTAL, LAST, LAST_OK, SUM }

@Serializable
sealed interface FirstToSolve {
    @Serializable
    @SerialName("auto")
    data object Auto : FirstToSolve

    @Serializable
    @SerialName("hidden")
    data object Hidden : FirstToSolve

    @Serializable
    @SerialName("custom")
    data class Custom(val runId: String) : FirstToSolve
}

@Serializable
data class Team(
    val id: String,
    val name: String,
    val displayName: String,
    val groupIds: List<String>,
    val hashTag: String?,
    val isHidden: Boolean,
    val isOutOfContest: Boolean,
    val organizationId: String?,
    val color: String?,
)

@Serializable
data class Group(val id: String, val name: String, val isHidden: Boolean, val isOutOfContest: Boolean)

@Serializable
data class Organization(
    val id: String,
    val displayName: String,
    val name: String,
    val country: String?,
    val countrySubdivision: String?,
)

@Serializable
data class Language(val id: String, val name: String, val extensions: List<String>)

@Serializable
@SerialName("run.v1")
data class Run(
    val id: String,
    val problemId: String,
    val teamId: String,
    val contestTimeMs: Long,
    val languageId: String?,
    val testedTimeMs: Long?,
    val isHidden: Boolean,
    val accountId: String?,
    val result: Result,
) : ContestUpdate

@Serializable
sealed interface Result {
    @Serializable
    @SerialName("pending")
    data class Pending(val testedPart: Double, val isAfterFirstOk: Boolean) : Result

    @Serializable
    @SerialName("icpc")
    data class Icpc(val verdict: Verdict, val isFirstToSolveRun: Boolean, val isAfterFirstOk: Boolean) : Result

    @Serializable
    @SerialName("ioi")
    data class Ioi(
        val score: List<Double>,
        val wrongVerdict: Verdict?,
        val difference: Double,
        val scoreAfter: Double,
        val isFirstBestRun: Boolean,
        val isFirstBestTeamRun: Boolean,
    ) : Result
}

@Serializable
data class Verdict(val shortName: String, val addsPenalty: Boolean, val accepted: Boolean)
