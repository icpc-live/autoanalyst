package org.icpclive.autoanalyst.adapter

import org.icpclive.autoanalyst.model.v1.ContestMetadata
import org.icpclive.autoanalyst.model.v1.FirstToSolve
import org.icpclive.autoanalyst.model.v1.Group
import org.icpclive.autoanalyst.model.v1.Language
import org.icpclive.autoanalyst.model.v1.Organization
import org.icpclive.autoanalyst.model.v1.PenaltyRounding
import org.icpclive.autoanalyst.model.v1.Phase
import org.icpclive.autoanalyst.model.v1.Problem
import org.icpclive.autoanalyst.model.v1.ScoreMerge
import org.icpclive.autoanalyst.model.v1.Scoring
import org.icpclive.autoanalyst.model.v1.Team
import org.icpclive.cds.InfoUpdate
import org.icpclive.cds.api.Color
import org.icpclive.cds.api.ContestInfo
import org.icpclive.cds.api.ContestResultType
import org.icpclive.cds.api.ContestStatus
import org.icpclive.cds.api.FtsMode
import org.icpclive.cds.api.GroupInfo
import org.icpclive.cds.api.InefficientContestInfoApi
import org.icpclive.cds.api.LanguageInfo
import org.icpclive.cds.api.OrganizationInfo
import org.icpclive.cds.api.PenaltyRoundingMode
import org.icpclive.cds.api.ProblemInfo
import org.icpclive.cds.api.ScoreMergeMode
import org.icpclive.cds.api.TeamInfo
import org.icpclive.cds.api.toGroupId
import org.icpclive.cds.api.toLanguageId
import org.icpclive.cds.api.toOrganizationId
import org.icpclive.cds.api.toProblemId
import org.icpclive.cds.api.toRunId
import org.icpclive.cds.api.toTeamId
import kotlin.time.Duration.Companion.milliseconds

// Traverse each source list once, preserving the original order.
@OptIn(InefficientContestInfoApi::class)
fun InfoUpdate.toModel(): ContestMetadata = with(newInfo) {
    ContestMetadata(
        name = name,
        phase = status.toModel(),
        scoring = Scoring.valueOf(resultType.name),
        durationMs = contestLength.inWholeMilliseconds,
        freezeTimeMs = freezeTime?.inWholeMilliseconds,
        problems = problemList.map { it.toModel() },
        teams = teamList.map { it.toModel() },
        groups = groupList.map { Group(it.id.value, it.displayName, it.isHidden, it.isOutOfContest) },
        organizations = organizationList.map { Organization(it.id.value, it.displayName, it.fullName, it.country, it.countrySubdivision) },
        languages = languagesList.map { Language(it.id.value, it.name, it.extensions) },
        penaltyRounding = PenaltyRounding.valueOf(penaltyRoundingMode.name),
        penaltyPerWrongAttemptMs = penaltyPerWrongAttempt.inWholeMilliseconds,
        showTeamsWithoutSubmissions = showTeamsWithoutSubmissions,
        mainScoreboardGroupId = mainScoreboardGroupId?.value,
        emulationSpeed = emulationSpeed,
        supportsFinalization = cdsSupportsFinalization,
    )
}

fun ContestMetadata.toLive(): InfoUpdate = InfoUpdate(
    ContestInfo(
        name = name,
        status = phase.toLive(),
        resultType = ContestResultType.valueOf(scoring.name),
        contestLength = durationMs.milliseconds,
        freezeTime = freezeTimeMs?.milliseconds,
        problemList = problems.map { it.toLive() },
        teamList = teams.map { it.toLive() },
        groupList = groups.map { GroupInfo(it.id.toGroupId(), it.name, it.isHidden, it.isOutOfContest) },
        organizationList = organizations.map {
            OrganizationInfo(
                id = it.id.toOrganizationId(),
                displayName = it.displayName,
                fullName = it.name,
                logo = emptyList(),
                country = it.country,
                countrySubdivision = it.countrySubdivision,
            )
        },
        languagesList = languages.map { LanguageInfo(it.id.toLanguageId(), it.name, it.extensions) },
        penaltyRoundingMode = PenaltyRoundingMode.valueOf(penaltyRounding.name),
        penaltyPerWrongAttempt = penaltyPerWrongAttemptMs.milliseconds,
        showTeamsWithoutSubmissions = showTeamsWithoutSubmissions,
        mainScoreboardGroupId = mainScoreboardGroupId?.toGroupId(),
        emulationSpeed = emulationSpeed,
        cdsSupportsFinalization = supportsFinalization,
    ),
)

private fun ContestStatus.toModel(): Phase = when (this) {
    is ContestStatus.BEFORE -> Phase.Before(holdTime?.inWholeMilliseconds, scheduledStartAt)
    is ContestStatus.RUNNING -> Phase.Running(startedAt, frozenAt, isFake)
    is ContestStatus.OVER -> Phase.Over(startedAt, finishedAt, frozenAt)
    is ContestStatus.FINALIZED -> Phase.Finalized(startedAt, finishedAt, finalizedAt, frozenAt)
}

private fun Phase.toLive(): ContestStatus = when (this) {
    is Phase.Before -> ContestStatus.BEFORE(holdTimeMs?.milliseconds, scheduledStartAt)
    is Phase.Running -> ContestStatus.RUNNING(startedAt, frozenAt, isFake)
    is Phase.Over -> ContestStatus.OVER(startedAt, finishedAt, frozenAt)
    is Phase.Finalized -> ContestStatus.FINALIZED(startedAt, finishedAt, finalizedAt, frozenAt)
}

private fun ProblemInfo.toModel() = Problem(
    id = id.value,
    label = displayName,
    name = fullName,
    ordinal = ordinal,
    minScore = minScore,
    maxScore = maxScore,
    color = color?.value,
    scoreMerge = scoreMergeMode?.let { ScoreMerge.valueOf(it.name) },
    isHidden = isHidden,
    weight = weight,
    firstToSolve = when (val mode = ftsMode) {
        FtsMode.Auto -> FirstToSolve.Auto
        FtsMode.Hidden -> FirstToSolve.Hidden
        is FtsMode.Custom -> FirstToSolve.Custom(mode.runId.value)
    },
)

private fun Problem.toLive() = ProblemInfo(
    id = id.toProblemId(),
    displayName = label,
    fullName = name,
    ordinal = ordinal,
    minScore = minScore,
    maxScore = maxScore,
    color = color?.let { requireNotNull(Color.normalize(it)) },
    scoreMergeMode = scoreMerge?.let { ScoreMergeMode.valueOf(it.name) },
    isHidden = isHidden,
    weight = weight,
    ftsMode = when (val mode = firstToSolve) {
        FirstToSolve.Auto -> FtsMode.Auto
        FirstToSolve.Hidden -> FtsMode.Hidden
        is FirstToSolve.Custom -> FtsMode.Custom(mode.runId.toRunId())
    },
)

private fun TeamInfo.toModel() = Team(
    id = id.value,
    name = fullName,
    displayName = displayName,
    groupIds = groups.map { it.value },
    hashTag = hashTag,
    isHidden = isHidden,
    isOutOfContest = isOutOfContest,
    organizationId = organizationId?.value,
    color = color?.value,
)

private fun Team.toLive() = TeamInfo(
    id = id.toTeamId(),
    fullName = name,
    displayName = displayName,
    groups = groupIds.map { it.toGroupId() },
    hashTag = hashTag,
    medias = emptyMap(),
    isHidden = isHidden,
    isOutOfContest = isOutOfContest,
    organizationId = organizationId?.toOrganizationId(),
    color = color?.let { requireNotNull(Color.normalize(it)) },
)
