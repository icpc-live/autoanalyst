package org.icpclive.autoanalyst.api

import io.ktor.client.plugins.timeout
import io.ktor.client.request.get
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpStatusCode
import io.ktor.http.encodeURLPathPart
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.decodeFromJsonElement
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import org.icpclive.autoanalyst.model.v1.Phase
import org.icpclive.autoanalyst.model.v1.Result
import org.icpclive.autoanalyst.model.v1.Run
import org.icpclive.autoanalyst.model.v1.Verdict
import org.icpclive.cds.api.Color
import org.icpclive.cds.ktor.createHttpClient
import org.icpclive.cds.ktor.setupAuth
import org.icpclive.cds.plugins.clics.ClicsSettings
import org.icpclive.cds.settings.UrlOrLocalPath
import org.icpclive.cds.tunning.OverrideContestSettings
import org.icpclive.clics.FeedVersion
import org.icpclive.clics.clicsEventsSerializersModule
import org.icpclive.clics.events.ContestEvent
import org.icpclive.clics.events.Event
import org.icpclive.clics.events.JudgementEvent
import org.icpclive.clics.events.JudgementTypeEvent
import org.icpclive.clics.events.ProblemEvent
import org.icpclive.clics.events.StateEvent
import org.icpclive.clics.events.SubmissionEvent
import org.icpclive.clics.events.TeamEvent
import org.icpclive.clics.objects.State
import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes
import org.icpclive.cds.api.Verdict as NativeVerdict

internal data class TargetTeam(val name: String, val display: String, val hidden: Boolean, val organization: String?, val groups: Set<String>)
internal data class TargetProblem(val name: String, val label: String, val ordinal: Int, val color: String?)

internal data class RestTarget(
    val name: String,
    val durationMs: Long,
    val freezeTimeMs: Long,
    val penaltyMs: Long,
    val phase: Phase,
    val teams: Map<String, TargetTeam>,
    val problems: Map<String, TargetProblem>,
    val runs: Map<String, Run>,
    val thawed: Boolean,
)

private fun State.phase(): Phase = when {
    endOfUpdates != null -> Phase.Finalized(requireNotNull(started), requireNotNull(ended), requireNotNull(endOfUpdates), frozen)
    ended != null -> Phase.Over(requireNotNull(started), requireNotNull(ended), frozen)
    started != null -> Phase.Running(requireNotNull(started), frozen, false)
    else -> Phase.Before(null, null)
}

// Decode each REST resource using the same version-specific serializers as the
// native feed. Judgements live only inside a single fetch.
internal class ClicsRest(settings: ClicsSettings, source: Ingestion) : AutoCloseable {
    private val feed = settings.feeds.single()
    private val base = feed.source as UrlOrLocalPath.Url
    private val url = base.subDir("contests").subDir(feed.contestId.encodeURLPathPart()).value
    private val http = settings.network.createHttpClient { followRedirects = false }
    private val overrideFreeze = source.tuning.filterIsInstance<OverrideContestSettings>().mapNotNull { it.freezeTime }.lastOrNull()
    private val decoder = Json {
        ignoreUnknownKeys = true
        explicitNulls = false
        serializersModule = clicsEventsSerializersModule(FeedVersion.valueOf(feed.feedVersion.name), "rest")
    }

    private suspend fun read(path: String) = http.get(url + path) {
        setupAuth(base.auth)
        timeout { requestTimeoutMillis = 10_000 }
    }.let {
        check(it.status == HttpStatusCode.OK)
        Json.parseToJsonElement(it.bodyAsText())
    }

    private fun decode(kind: String, data: JsonObject): Event = decoder.decodeFromJsonElement(
        buildJsonObject {
            put("type", kind)
            put("token", "snapshot")
            data["id"]?.let { put("id", it) }
            put("data", data)
        },
    )

    private suspend fun collection(kind: String) = read("/$kind").jsonArray.map { decode(kind, it.jsonObject) }

    suspend fun fetch(): RestTarget {
        val contest = (decode("contest", read("").jsonObject) as ContestEvent).data
        require(contest.id == feed.contestId)
        val state = (decode("state", read("/state").jsonObject) as StateEvent).data
        val thawed = state.unfrozen != null || state.thawed != null
        val freeze = contest.duration - (contest.scoreboardFreezeDuration ?: Duration.ZERO)
        val teams = collection("teams").associate {
            val t = requireNotNull((it as TeamEvent).data)
            t.id to TargetTeam(t.name, t.displayName ?: t.name, t.hidden ?: false, t.organizationId, t.groupIds.toSet())
        }
        val problems = collection("problems").associate {
            val p = requireNotNull((it as ProblemEvent).data)
            p.id to TargetProblem(p.name, p.label, p.ordinal, p.rgb?.let { rgb -> Color.normalize(rgb)?.value })
        }
        val types = collection("judgement-types").map { requireNotNull((it as JudgementTypeEvent).data) }.associateBy { it.id }
        val submissions = collection("submissions").map { requireNotNull((it as SubmissionEvent).data) }
        val judgements = collection("judgements").map { requireNotNull((it as JudgementEvent).data) }
            .filter { it.current != false }.groupBy { it.submissionId }
        val runs = submissions.associate { submission ->
            val judgement = judgements[submission.id]?.maxByOrNull { it.startContestTime }
            val type = (judgement?.judgementTypeId ?: judgement?.simplifiedJudgementTypeId)?.let { types[it] }
            val result = if (type == null) {
                Result.Pending(0.0, false)
            } else {
                val verdict = NativeVerdict.lookup(type.id, type.penalty, type.solved)
                Result.Icpc(Verdict(verdict.shortName, verdict.isAddingPenalty, verdict.isAccepted), false, false)
            }
            val run = Run(
                id = submission.id,
                teamId = submission.teamId ?: "account\$\$${requireNotNull(submission.accountId)}",
                problemId = submission.problemId,
                contestTimeMs = submission.contestTime.inWholeMilliseconds,
                testedTimeMs = judgement?.endContestTime?.inWholeMilliseconds,
                languageId = submission.languageId,
                accountId = submission.accountId,
                isHidden = false,
                result = result,
            )
            run.id to run.visible((overrideFreeze ?: freeze).inWholeMilliseconds, thawed)
        }
        val phase = if (state.started == null) {
            Phase.Before(contest.countdownPauseTime?.inWholeMilliseconds, contest.startTime)
        } else {
            state.phase()
        }
        return RestTarget(
            contest.formalName ?: contest.name ?: "Unknown", contest.duration.inWholeMilliseconds, freeze.inWholeMilliseconds,
            (contest.penaltyTime ?: 20.minutes).inWholeMilliseconds, phase, teams, problems, runs, thawed,
        )
    }

    override fun close() = http.close()
}
