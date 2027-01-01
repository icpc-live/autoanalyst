package org.icpclive.autoanalyst.api

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import org.icpclive.autoanalyst.adapter.toModel
import org.icpclive.autoanalyst.model.v1.Run
import org.icpclive.cds.CommentaryMessagesUpdate
import org.icpclive.cds.InfoUpdate
import org.icpclive.cds.RunUpdate
import org.icpclive.cds.plugins.clics.ClicsSettings
import org.icpclive.cds.settings.toFlow
import kotlin.time.TimeSource

internal class SynchronizationFailed : RuntimeException()

internal class StartupTimers(private val config: SynchronizationConfig) {
    private var first = false
    private var target = false
    private var lastChange = 0L
    val phase get() = if (!first) {
        "initial_data"
    } else if (!target) {
        "rest_target"
    } else {
        "matching"
    }

    fun changed(now: Long) {
        first = true
        lastChange = now
    }

    fun targetReady(now: Long) {
        target = true
        lastChange = now
    }

    fun remaining(now: Long): Long = when {
        !first -> config.initialDataTimeout.toMillis() - now

        !target -> Long.MAX_VALUE

        // REST requests have their own finite timeout.
        else -> config.inactivityTimeout.toMillis() - (now - lastChange)
    }
}

private sealed interface Signal {
    data class Update(val event: Observation) : Signal
    data class Target(val value: RestTarget?) : Signal
}

private class Diagnostics(private val progress: Progress) {
    private var previous = emptySet<String>()
    private var persistent = 0

    suspend fun check(input: LiveInput, target: RestTarget?) {
        if (target == null) {
            progress.report("live", previous, persistent, failed = true)
            return
        }
        if (target.thawed) input.reconcileThaw(target.runs)
        input.commit()
        val current = Compatibility(target, live = true).apply { compare(input) }.issues
        val repeated = current.intersect(previous)
        persistent = repeated.size
        if (persistent > 0) {
            log.atWarn().addKeyValue("count", persistent).addKeyValue("sample", repeated.take(8))
                .log("persistent_clics_differences")
        }
        previous = current
        progress.report("live", current, persistent)
    }
}

internal suspend fun Ingestion.followClics(store: GenerationStore, config: SynchronizationConfig): Unit = coroutineScope {
    val clics = settings as ClicsSettings
    val input = LiveInput(store)
    val diagnostics = Diagnostics(store.progress)
    val timers = StartupTimers(config)
    val start = TimeSource.Monotonic.markNow()
    fun now() = start.elapsedNow().inWholeMilliseconds
    val signals = Channel<Signal>(64)
    val synchronized = CompletableDeferred<Unit>()
    launch {
        // Exclude the native loader's synthetic empty contest before preload.
        clics.toFlow().drop(1).collect {
            when (it) {
                is InfoUpdate -> signals.send(Signal.Update(plan.metadata(it.newInfo)))

                is RunUpdate -> {
                    sources?.discover(it.newInfo)
                    signals.send(Signal.Update(Observation(it.toModel())))
                }

                is CommentaryMessagesUpdate -> Unit
            }
        }
    }
    launch {
        ClicsRest(clics, this@followClics).use { client ->
            while (true) {
                val target = try {
                    client.fetch()
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    log.atWarn().addKeyValue("cause", e.javaClass.simpleName).log("rest_request_failed")
                    null
                }
                signals.send(Signal.Target(target))
                synchronized.await()
                delay(config.consistencyCheckInterval.toMillis())
            }
        }
    }
    var comparison: Compatibility? = null
    while (true) {
        val wait = if (input.generation == null) timers.remaining(now()) else Long.MAX_VALUE
        val signal = withTimeoutOrNull(wait) { signals.receive() }
        if (signal == null) {
            val issues = comparison?.issues.orEmpty()
            store.progress.report("timeout", issues)
            log.atError().addKeyValue("phase", timers.phase).addKeyValue("elapsedMs", now())
                .addKeyValue("discrepancies", issues.size).addKeyValue("sample", issues.take(8)).log("synchronization_timeout")
            throw SynchronizationFailed()
        }
        when (signal) {
            is Signal.Update -> {
                if (!input.accept(signal.event)) continue
                if (input.generation != null) {
                    input.commit()
                    continue
                }
                timers.changed(now())
                val data = signal.event.data
                if (data is Run) comparison?.compareRun(data.id, input.runs[data.id]) else comparison?.compare(input)
            }

            is Signal.Target -> {
                val target = signal.value
                if (target != null) store.progress.lastSuccessfulCheckAt = kotlin.time.Clock.System.now()
                if (input.generation != null) {
                    diagnostics.check(input, target)
                    continue
                }
                if (target == null) {
                    store.progress.report("rest_target", failed = true)
                    log.atError().addKeyValue("phase", "rest_target").log("synchronization_failed")
                    throw SynchronizationFailed()
                }
                timers.targetReady(now())
                if (target.thawed) input.reconcileThaw(target.runs)
                comparison = Compatibility(target).apply { compare(input) }
            }
        }
        val issues = comparison?.issues
        if (issues != null && issues.isEmpty()) {
            input.commit()
            comparison = null
            store.progress.report("live")
            synchronized.complete(Unit)
        } else {
            store.progress.report(timers.phase, issues.orEmpty())
        }
    }
}
