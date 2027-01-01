package org.icpclive.autoanalyst.adapter

import org.icpclive.autoanalyst.model.v1.Result
import org.icpclive.autoanalyst.model.v1.Run
import org.icpclive.autoanalyst.model.v1.Verdict
import org.icpclive.cds.RunUpdate
import org.icpclive.cds.api.RunInfo
import org.icpclive.cds.api.RunResult
import org.icpclive.cds.api.toAccountId
import org.icpclive.cds.api.toLanguageId
import org.icpclive.cds.api.toProblemId
import org.icpclive.cds.api.toRunId
import org.icpclive.cds.api.toTeamId
import kotlin.time.Duration.Companion.milliseconds
import org.icpclive.cds.api.Verdict as LiveVerdict

fun RunUpdate.toModel(): Run = with(newInfo) {
    Run(
        id = id.value,
        problemId = problemId.value,
        teamId = teamId.value,
        contestTimeMs = time.inWholeMilliseconds,
        languageId = languageId?.value,
        testedTimeMs = testedTime?.inWholeMilliseconds,
        isHidden = isHidden,
        accountId = accountId?.value,
        result = result.toModel(),
    )
}

fun Run.toLive(): RunUpdate = RunUpdate(
    RunInfo(
        id = id.toRunId(),
        problemId = problemId.toProblemId(),
        teamId = teamId.toTeamId(),
        time = contestTimeMs.milliseconds,
        languageId = languageId?.toLanguageId(),
        testedTime = testedTimeMs?.milliseconds,
        isHidden = isHidden,
        accountId = accountId?.toAccountId(),
        result = result.toLive(),
    ),
)

private fun RunResult.toModel(): Result = when (this) {
    is RunResult.InProgress -> Result.Pending(testedPart, isAfterFirstOk)
    is RunResult.ICPC -> Result.Icpc(verdict.toModel(), isFirstToSolveRun, isAfterFirstOk)
    is RunResult.IOI -> Result.Ioi(score, wrongVerdict?.toModel(), difference, scoreAfter, isFirstBestRun, isFirstBestTeamRun)
}

private fun Result.toLive(): RunResult = when (this) {
    is Result.Pending -> RunResult.InProgress(testedPart, isAfterFirstOk)
    is Result.Icpc -> RunResult.ICPC(verdict.toLive(), isFirstToSolveRun, isAfterFirstOk)
    is Result.Ioi -> RunResult.IOI(score, wrongVerdict?.toLive(), difference, scoreAfter, isFirstBestRun, isFirstBestTeamRun)
}

private fun LiveVerdict.toModel() = Verdict(shortName, isAddingPenalty, isAccepted)

// Native lookup falls back to a generic verdict. Never reinterpret a stored result silently.
private fun Verdict.toLive(): LiveVerdict = LiveVerdict.all.single {
    it.shortName == shortName && it.isAddingPenalty == addsPenalty && it.isAccepted == accepted
}
