package org.icpclive.autoanalyst.adapter

import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.encodeToJsonElement
import org.icpclive.autoanalyst.model.v1.ContestMetadata
import org.icpclive.autoanalyst.model.v1.ContestUpdate
import org.icpclive.autoanalyst.model.v1.Run
import org.icpclive.cds.InfoUpdate
import org.icpclive.cds.RunUpdate
import org.icpclive.cds.api.Color
import org.icpclive.cds.api.ContestInfo
import org.icpclive.cds.api.ContestResultType
import org.icpclive.cds.api.ContestStatus
import org.icpclive.cds.api.FtsMode
import org.icpclive.cds.api.GroupInfo
import org.icpclive.cds.api.LanguageInfo
import org.icpclive.cds.api.MediaType
import org.icpclive.cds.api.OrganizationInfo
import org.icpclive.cds.api.PenaltyRoundingMode
import org.icpclive.cds.api.ProblemInfo
import org.icpclive.cds.api.RunInfo
import org.icpclive.cds.api.RunResult
import org.icpclive.cds.api.ScoreMergeMode
import org.icpclive.cds.api.TeamInfo
import org.icpclive.cds.api.Verdict
import org.icpclive.cds.api.toAccountId
import org.icpclive.cds.api.toGroupId
import org.icpclive.cds.api.toLanguageId
import org.icpclive.cds.api.toOrganizationId
import org.icpclive.cds.api.toProblemId
import org.icpclive.cds.api.toRunId
import org.icpclive.cds.api.toTeamId
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Instant

class AdapterTest {
    private val start = Instant.parse("2024-04-18T10:00:00.123Z")
    private val problem = ProblemInfo("bridges".toProblemId(), "A", "Bridges", 0)
    private val team = TeamInfo("007".toTeamId(), "Team Seven", "Seven", emptyList(), null, emptyMap(), false, false, null)
    private val contest = ContestInfo(
        name = "Practice",
        status = ContestStatus.RUNNING(start),
        resultType = ContestResultType.ICPC,
        contestLength = 5.hours,
        freezeTime = null,
        problemList = listOf(problem),
        teamList = listOf(team),
        groupList = emptyList(),
        organizationList = emptyList(),
        languagesList = emptyList(),
        penaltyRoundingMode = PenaltyRoundingMode.EACH_SUBMISSION_DOWN_TO_MINUTE,
    )
    private val run = RunInfo(
        "s-001".toRunId(),
        RunResult.InProgress(0.25),
        problem.id,
        team.id,
        7.minutes + 123.milliseconds,
        null,
    )

    private fun roundTrip(update: ContestUpdate, fixture: String? = null): ContestUpdate {
        val encoded = Json.encodeToJsonElement(update)
        if (fixture != null) {
            val json = requireNotNull(javaClass.getResource("/$fixture")).readText()
            assertEquals(Json.parseToJsonElement(json), encoded)
        }
        return Json.decodeFromString<ContestUpdate>(encoded.toString())
    }

    @Test
    fun versionedFixturesKeepOpaqueIdsUnitsAndMissingData() {
        val metadata = roundTrip(InfoUpdate(contest).toModel(), "contest.v1.json")
        assertEquals(contest, assertIs<ContestMetadata>(metadata).toLive().newInfo)
        val pending = roundTrip(RunUpdate(run).toModel(), "run.v1.json")
        assertEquals(run, assertIs<Run>(pending).toLive().newInfo)
        assertFailsWith<SerializationException> { Json.decodeFromString<ContestUpdate>("""{"type":"run.v2"}""") }
    }

    @Test
    fun privilegedMediaAndCustomFieldsStayOutOfBothUpdates() {
        val media = listOf(MediaType.Text("https://example.invalid/private"))
        val enriched = team.copy(sourceTemplate = media, customFields = mapOf("secret" to "private"))
        assertEquals(InfoUpdate(contest).toModel(), InfoUpdate(contest.copy(teamList = listOf(enriched))).toModel())
        assertEquals(RunUpdate(run).toModel(), RunUpdate(run.copy(sourceFiles = media)).toModel())
    }

    @Test
    fun roundTripsScoringMetadataAndAllContestPhases() {
        val group = GroupInfo("g-1".toGroupId(), "Regional", true, false)
        val org = OrganizationInfo("01".toOrganizationId(), "North", "North University", emptyList(), "US", countrySubdivision = "MA")
        val freeze = start + 4.hours
        val end = start + 5.hours
        val phases = listOf(
            ContestStatus.BEFORE(),
            ContestStatus.BEFORE(123.milliseconds, start),
            ContestStatus.RUNNING(start, freeze, true),
            ContestStatus.OVER(start, end, freeze),
            ContestStatus.FINALIZED(start, end, end + 1.minutes, freeze),
        )
        val scoring = contest.copy(
            resultType = ContestResultType.IOI,
            freezeTime = 4.hours,
            problemList = ScoreMergeMode.entries.mapIndexed { index, mode ->
                problem.copy(
                    id = "p$index".toProblemId(), ordinal = index, minScore = 0.0, maxScore = 100.0,
                    scoreMergeMode = mode, isHidden = true, weight = 2, color = Color.normalize("#abcdef"),
                    ftsMode = if (index == 0) FtsMode.Custom(run.id) else FtsMode.Hidden,
                )
            },
            teamList = listOf(team.copy(groups = listOf(group.id), organizationId = org.id, isOutOfContest = true)),
            groupList = listOf(group),
            organizationList = listOf(org),
            languagesList = listOf(LanguageInfo("cpp".toLanguageId(), "C++", listOf("cpp"))),
            mainScoreboardGroupId = group.id,
            showTeamsWithoutSubmissions = false,
            penaltyPerWrongAttempt = 15.minutes,
            emulationSpeed = 2.5,
            cdsSupportsFinalization = true,
        )
        for (phase in phases) {
            for (mode in PenaltyRoundingMode.entries) {
                val info = scoring.copy(status = phase, penaltyRoundingMode = mode)
                val decoded = roundTrip(InfoUpdate(info).toModel())
                assertEquals(info, assertIs<ContestMetadata>(decoded).toLive().newInfo)
            }
        }
    }

    @Test
    fun roundTripsEveryVerdictIncludingBothCompilationPenaltiesAndPartialScores() {
        val results = Verdict.all.map { RunResult.ICPC(it, isFirstToSolveRun = it.isAccepted, isAfterFirstOk = !it.isAccepted) } +
            RunResult.IOI(listOf(12.5, 30.0), Verdict.WrongAnswer, -2.5, 42.5, false, true)
        for (result in results) {
            val input = run.copy(
                result = result,
                testedTime = 421_345.milliseconds,
                languageId = "cpp".toLanguageId(),
                accountId = "a-0".toAccountId(),
                isHidden = true,
            )
            val decoded = roundTrip(RunUpdate(input).toModel())
            assertEquals(input, assertIs<Run>(decoded).toLive().newInfo)
        }
    }
}
