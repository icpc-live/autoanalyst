package org.icpclive.autoanalyst.api

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import org.icpclive.autoanalyst.adapter.toModel
import org.icpclive.autoanalyst.model.v1.ContestMetadata
import org.icpclive.autoanalyst.model.v1.ContestUpdate
import org.icpclive.autoanalyst.model.v1.Result
import org.icpclive.autoanalyst.model.v1.Run
import org.icpclive.cds.CommentaryMessagesUpdate
import org.icpclive.cds.InfoUpdate
import org.icpclive.cds.RunUpdate
import org.icpclive.cds.plugins.clics.ClicsFeed
import org.icpclive.cds.plugins.clics.ClicsSettings
import org.icpclive.cds.settings.UrlOrLocalPath
import org.icpclive.cds.settings.toFlow
import org.icpclive.clics.FeedVersion
import org.icpclive.clics.clicsEventsSerializersModule
import org.icpclive.clics.events.ContestEvent
import org.icpclive.clics.events.Event
import org.icpclive.clics.events.StateEvent
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.BasicFileAttributes
import java.time.Instant
import kotlin.time.Duration.Companion.seconds

internal data class Observation(val data: ContestUpdate, val recordedAt: Instant = Instant.now())

internal suspend fun Ingestion.replay(): List<Observation> = withContext(Dispatchers.IO) {
    val clics = settings as? ClicsSettings
    val feed = clics?.feeds?.singleOrNull()
    val base = (feed?.source as? UrlOrLocalPath.Local)?.value
    if (feed == null || base == null || clics.emulation != null || clics.previousDays.isNotEmpty()) {
        throw ConfigError("ingestion.settingsFile must select one local CLICS feed without emulation or previous days")
    }
    if (tuning.isNotEmpty()) throw ConfigError("ingestion.tuningFiles must be empty until tuning is supported")
    val file = base.resolve(feed.eventFeedPath ?: "contests/${feed.contestId}").resolve(feed.eventFeedName)
    if (!Files.isRegularFile(file)) throw ConfigError("ingestion.settingsFile must resolve to a regular event feed file")
    val before = Files.readAttributes(file, BasicFileAttributes::class.java)
    feed.validateFile(file)

    val observations = mutableListOf<Observation>()
    // The pinned loader emits empty placeholder metadata before reading any events.
    // Only successful completion of the local flow establishes the finite boundary.
    withTimeout(120.seconds) {
        clics.toFlow().drop(1).collect { update ->
            when (update) {
                is InfoUpdate -> observations.add(Observation(update.toModel()))
                is RunUpdate -> observations.add(Observation(update.toModel()))
                is CommentaryMessagesUpdate -> Unit
            }
        }
    }
    val after = Files.readAttributes(file, BasicFileAttributes::class.java)
    if (before.fileKey() != after.fileKey() || before.size() != after.size() || before.lastModifiedTime() != after.lastModifiedTime()) {
        throw ConfigError("The local CLICS feed changed during replay")
    }
    observations
}

// live-v3 skips malformed lines during streaming. A finite import must fail as a
// whole instead. Use its own version-specific event decoder and never log input.
private fun ClicsFeed.validateFile(file: Path) {
    val decoder = Json {
        ignoreUnknownKeys = true
        explicitNulls = false
        serializersModule = clicsEventsSerializersModule(FeedVersion.valueOf(feedVersion.name), "feed0$")
    }
    var contestSeen = false
    var ended = false
    Files.newBufferedReader(file).useLines { lines ->
        lines.filter { it.isNotEmpty() }.forEachIndexed { index, line ->
            try {
                require(!ended)
                val event = decoder.decodeFromString<Event>(line)
                if (event is ContestEvent) contestSeen = true
                if (event is StateEvent && event.data.endOfUpdates != null) ended = true
            } catch (_: Exception) {
                log.atError().addKeyValue("event", index + 1).log("invalid_clics_event")
                error("Invalid CLICS input")
            }
        }
    }
    if (!contestSeen) throw ConfigError("The local CLICS feed is missing the contest event")
}

internal fun normalize(observations: List<Observation>): List<Observation> {
    require(observations.firstOrNull()?.data is ContestMetadata)
    // EOF can synthesize FINALIZED, which does not establish a thaw. Until
    // explicit thaw reconciliation, conservatively protect the entire history.
    val freeze = observations.mapNotNull { (it.data as? ContestMetadata)?.freezeTimeMs }.minOrNull()
    var metadata: ContestMetadata? = null
    val runs = mutableMapOf<String, Run>()
    return buildList {
        for (observation in observations) {
            when (val data = observation.data) {
                is ContestMetadata -> {
                    if (data != metadata) add(observation)
                    metadata = data
                }

                is Run -> {
                    val visible = if (freeze != null && data.contestTimeMs >= freeze) {
                        data.copy(result = Result.Pending(0.0, false), testedTimeMs = null)
                    } else {
                        data
                    }
                    if (runs.put(visible.id, visible) != visible) add(observation.copy(data = visible))
                }
            }
        }
    }
}
