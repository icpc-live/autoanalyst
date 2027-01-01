package org.icpclive.autoanalyst.api

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import org.icpclive.autoanalyst.adapter.toModel
import org.icpclive.autoanalyst.config.ConfigError
import org.icpclive.autoanalyst.model.v1.ContestMetadata
import org.icpclive.cds.ContestParseResult
import org.icpclive.cds.FullReloadContestDataSource
import org.icpclive.cds.RunUpdate
import org.icpclive.cds.plugins.clics.ClicsSettings
import org.icpclive.cds.settings.CDSSettings
import org.icpclive.cds.settings.UrlOrLocalPath

internal sealed interface SourceMode {
    data object File : SourceMode
    data object Http : SourceMode
    class Full(val source: FullReloadContestDataSource) : SourceMode
}

internal fun CDSSettings.mode(): SourceMode {
    if (emulation != null || previousDays.isNotEmpty()) {
        throw ConfigError("ingestion.settingsFile cannot use emulation or previous days during synchronization")
    }
    if (this is ClicsSettings) {
        val feed = feeds.singleOrNull() ?: throw ConfigError("ingestion.settingsFile requires exactly one CLICS feed")
        return when (feed.source) {
            is UrlOrLocalPath.Url -> SourceMode.Http
            is UrlOrLocalPath.Local -> SourceMode.File
        }
    }
    val source = try {
        toDataSource()
    } catch (_: Exception) {
        throw ConfigError("Cannot initialize the source in ingestion.settingsFile")
    }
    if (source !is FullReloadContestDataSource) {
        throw ConfigError("Unsupported incremental source in ingestion.settingsFile: no synchronization policy")
    }
    return SourceMode.Full(source)
}

private class Snapshot(result: ContestParseResult, tuning: Tuning) {
    val metadata = tuning.metadata(result.contestInfo)
    val runs = result.runs.sortedBy { it.time }.map { RunUpdate(it).toModel() }
    val ids = runs.mapTo(hashSetOf()) { it.id }

    init {
        val info = metadata.data as ContestMetadata
        val teams = info.teams.mapTo(hashSetOf()) { it.id }
        val problems = info.problems.mapTo(hashSetOf()) { it.id }
        require(ids.size == runs.size && teams.size == info.teams.size && problems.size == info.problems.size)
        require(runs.all { it.isHidden || (it.teamId in teams && it.problemId in problems) })
    }
}

internal class FullReload(private val store: GenerationStore, private val tuning: Tuning, private val sources: SourceQueue? = null) {
    private val input = LiveInput(store)

    suspend fun poll(source: FullReloadContestDataSource) {
        // Never let a failed or partial poll change the last good comparison base.
        val snapshot = try {
            val result = source.loadOnce()
            Snapshot(result, tuning).also { if (sources != null) result.runs.forEach(sources::discover) }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            log.atWarn().addKeyValue("cause", e.javaClass.simpleName).log("full_reload_failed")
            store.progress.report(if (input.generation == null) "initial_data" else "live", failed = true)
            return
        }
        input.accept(snapshot.metadata)
        for (run in snapshot.runs) input.accept(Observation(run))
        // Only a successful complete load supplies negative evidence. Match the
        // native CLICS representation of a removed submission with a hidden run.
        val removed = input.runs.values.filter { !it.isHidden && it.id !in snapshot.ids }
        for (run in removed) input.accept(Observation(run.copy(isHidden = true)))
        input.commit()
        store.progress.lastSuccessfulCheckAt = kotlin.time.Clock.System.now()
        store.progress.report("live")
    }

    suspend fun follow(source: FullReloadContestDataSource, config: SynchronizationConfig) {
        while (currentCoroutineContext().isActive) {
            poll(source)
            delay(config.fullReloadInterval.toMillis())
        }
    }
}
