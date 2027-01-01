package org.icpclive.autoanalyst.api

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import org.icpclive.autoanalyst.adapter.toModel
import org.icpclive.autoanalyst.config.ConfigError
import org.icpclive.autoanalyst.model.v1.ContestMetadata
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
import kotlin.time.Duration.Companion.seconds

internal suspend fun Ingestion.replay(): List<Observation> = withContext(Dispatchers.IO) {
    val clics = settings as? ClicsSettings
    val feed = clics?.feeds?.singleOrNull()
    val base = (feed?.source as? UrlOrLocalPath.Local)?.value
    if (feed == null || base == null || clics.emulation != null || clics.previousDays.isNotEmpty()) {
        throw ConfigError("ingestion.settingsFile must select one local CLICS feed without emulation or previous days")
    }
    val file = base.resolve(feed.eventFeedPath ?: "contests/${feed.contestId}").resolve(feed.eventFeedName)
    if (!Files.isRegularFile(file)) throw ConfigError("ingestion.settingsFile must resolve to a regular event feed file")
    val before = Files.readAttributes(file, BasicFileAttributes::class.java)
    val thawed = feed.validateFile(file)

    val observations = mutableListOf<Observation>()
    // The pinned loader emits empty placeholder metadata before reading any events.
    // Only successful completion of the local flow establishes the finite boundary.
    withTimeout(120.seconds) {
        clics.toFlow().drop(1).collect { update ->
            when (update) {
                is InfoUpdate -> observations.add(plan.metadata(update.newInfo))

                is RunUpdate -> {
                    sources?.discover(update.newInfo)
                    observations.add(Observation(update.toModel()))
                }

                is CommentaryMessagesUpdate -> Unit
            }
        }
    }
    val safe = normalize(observations).toMutableList()
    val freeze = safe.mapNotNull { (it.data as? ContestMetadata)?.freezeTimeMs }.minOrNull()
    if (thawed && freeze != null && safe.any { it.data is Run && it.data.contestTimeMs >= freeze }) {
        // Consult the source afresh. Only the latest result per run is authoritative at thaw.
        val current = mutableMapOf<String, Run>()
        withTimeout(120.seconds) {
            clics.toFlow().collect {
                if (it is RunUpdate) current[it.newInfo.id.value] = it.toModel()
            }
        }
        current.values.filter { it.contestTimeMs >= freeze }.forEach { safe.add(Observation(it, thawed = true)) }
    }
    val after = Files.readAttributes(file, BasicFileAttributes::class.java)
    if (before.fileKey() != after.fileKey() || before.size() != after.size() || before.lastModifiedTime() != after.lastModifiedTime()) {
        throw ConfigError("The local CLICS feed changed during replay")
    }
    normalize(safe)
}

// live-v3 skips malformed lines during streaming. A finite import must fail as a
// whole instead. Use its own version-specific event decoder and never log input.
private fun ClicsFeed.validateFile(file: Path): Boolean {
    val decoder = Json {
        ignoreUnknownKeys = true
        explicitNulls = false
        serializersModule = clicsEventsSerializersModule(FeedVersion.valueOf(feedVersion.name), "feed0$")
    }
    var contestSeen = false
    var thawed = false
    val tokens = mutableSetOf<String>()
    var ended = false
    Files.newBufferedReader(file).useLines { lines ->
        lines.filter { it.isNotEmpty() }.forEachIndexed { index, line ->
            try {
                require(!ended)
                val event = decoder.decodeFromString<Event>(line)
                if (event.token?.let { !tokens.add(it.value) } == true) return@forEachIndexed
                if (event is StateEvent) thawed = event.data.thawed != null || event.data.unfrozen != null
                if (event is ContestEvent) contestSeen = true
                if (event is StateEvent && event.data.endOfUpdates != null) ended = true
            } catch (_: Exception) {
                log.atError().addKeyValue("event", index + 1).log("invalid_clics_event")
                error("Invalid CLICS input")
            }
        }
    }
    if (!contestSeen) throw ConfigError("The local CLICS feed is missing the contest event")
    return thawed
}
