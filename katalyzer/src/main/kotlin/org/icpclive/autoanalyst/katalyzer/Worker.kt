package org.icpclive.autoanalyst.katalyzer

import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.icpclive.autoanalyst.client.ApiException
import org.icpclive.autoanalyst.client.AutoAnalystClient
import org.icpclive.autoanalyst.client.IncompleteFeed
import org.icpclive.autoanalyst.model.v1.ContestMetadata
import org.icpclive.autoanalyst.model.v1.GenerationState
import org.icpclive.autoanalyst.model.v1.Run
import org.icpclive.autoanalyst.model.v1.WorkerFrame
import org.icpclive.autoanalyst.model.v1.WorkerHeartbeat
import org.icpclive.autoanalyst.model.v1.WorkerRegistration
import java.io.IOException

private suspend fun <T> retryTransient(action: suspend () -> T): T {
    var backoff = 250L
    while (true) {
        try {
            return action()
        } catch (e: Exception) {
            if (e !is IOException && e !is IncompleteFeed && !(e is ApiException && e.status in 500..599)) throw e
            log.atWarn().addKeyValue("cause", e.javaClass.simpleName).addKeyValue("delayMs", backoff).log("api_retry")
            delay(backoff)
            backoff = (backoff * 2).coerceAtMost(5_000)
        }
    }
}

private class Replay(val generation: Long) {
    var cursor = 0L
    var synchronized = false
    private var metadata: ContestMetadata? = null
    private val runs = mutableMapOf<String, Run>()

    fun apply(frame: WorkerFrame.Update) {
        when (val update = frame.data) {
            is ContestMetadata -> metadata = update
            is Run -> runs[update.id] = update
        }
        cursor = frame.sequence
    }

    fun complete() {
        checkNotNull(metadata)
        synchronized = true
        log.atInfo().addKeyValue("generation", generation).addKeyValue("throughSequence", cursor)
            .addKeyValue("submissions", runs.size).log("replay_complete")
    }
}

internal class Worker(private val client: AutoAnalystClient, private val contest: String, private val registration: WorkerRegistration) {
    private val id = registration.workerId
    private var replay: Replay? = null

    suspend fun run() {
        val session = retryTransient { client.register(contest, registration) }.sessionId
        log.atInfo().addKeyValue("workerId", id).addKeyValue("sessionId", session).log("worker_registered")
        try {
            coroutineScope {
                launch {
                    while (true) {
                        retryTransient { heartbeat(session) }
                        delay(1_000)
                    }
                }
                while (true) {
                    retryTransient { discoverAndReplay() }
                    delay(1_000)
                }
            }
        } finally {
            withContext(NonCancellable) {
                try {
                    withTimeout(3_000) { client.release(contest, id, session) }
                } catch (e: Exception) {
                    log.atWarn().addKeyValue("cause", e.javaClass.simpleName).log("worker_release_failed")
                }
            }
        }
    }

    private suspend fun heartbeat(session: String) {
        val state = replay
        try {
            client.heartbeat(contest, id, WorkerHeartbeat(session, state?.generation, state?.cursor ?: 0))
        } catch (e: ApiException) {
            if (e.status != 410) throw e
            // Discovery owns pipeline changes. Report liveness while it catches up.
            client.heartbeat(contest, id, WorkerHeartbeat(session))
        }
    }

    private suspend fun discoverAndReplay() {
        val generation = client.generations(contest).firstOrNull { it.state == GenerationState.STAGED } ?: return
        val state = replay?.takeIf { it.generation == generation.id } ?: Replay(generation.id).also {
            replay = it
            log.atInfo().addKeyValue("generation", generation.id).addKeyValue("after", 0).log("replay_started")
        }
        if (state.synchronized && state.cursor == generation.throughSequence) return
        state.synchronized = false
        try {
            client.eventFeed(contest, generation.id, state.cursor).collect { frame ->
                when (frame) {
                    is WorkerFrame.Update -> state.apply(frame)
                    is WorkerFrame.SyncComplete -> Unit // The client also checks for unexpected trailing frames.
                }
            }
            state.complete()
        } catch (e: ApiException) {
            if (e.status != 410) throw e
            replay = null
        }
    }
}
