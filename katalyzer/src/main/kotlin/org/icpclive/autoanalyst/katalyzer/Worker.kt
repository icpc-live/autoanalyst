package org.icpclive.autoanalyst.katalyzer

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.icpclive.autoanalyst.adapter.ScoringState
import org.icpclive.autoanalyst.adapter.withContestState
import org.icpclive.autoanalyst.client.ApiException
import org.icpclive.autoanalyst.client.AutoAnalystClient
import org.icpclive.autoanalyst.client.IncompleteFeed
import org.icpclive.autoanalyst.model.v1.CheckpointWrite
import org.icpclive.autoanalyst.model.v1.GenerationState
import org.icpclive.autoanalyst.model.v1.SequenceRange
import org.icpclive.autoanalyst.model.v1.WorkerFrame
import org.icpclive.autoanalyst.model.v1.WorkerHeartbeat
import org.icpclive.autoanalyst.model.v1.WorkerRegistration
import java.io.IOException

internal suspend fun <T> retryTransient(action: suspend () -> T): T {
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
}

internal class Worker(
    private val client: AutoAnalystClient,
    private val contest: String,
    private val registration: WorkerRegistration,
    private val minIntervalMs: Long,
) {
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
                    val generation = discover()
                    if (generation == null) delay(1_000) else follow(generation.id, session)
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

    private suspend fun discover() = retryTransient {
        client.generations(contest).firstOrNull { it.state == GenerationState.STAGED || it.state == GenerationState.ACTIVE }
    }

    private suspend fun follow(generation: Long, session: String) = coroutineScope {
        val progress = Replay(generation)
        replay = progress
        log.atInfo().addKeyValue("generation", generation).addKeyValue("after", 0).log("replay_started")
        val changes = MutableStateFlow<ScoreboardInput?>(null)
        var publisher: Job? = null
        try {
            val previous = retryTransient { client.workers(contest) }.sessions.singleOrNull { it.sessionId == session }?.progress
            var committed = previous?.takeIf { it.generationId == generation }?.committedThrough ?: 0L

            // Only one path owns this cursor: the scoreboard delivery coroutine or
            // the replay loop for a worker without a scoreboard. Rule declarations
            // still await actual evaluation and must never claim empty results.
            suspend fun completeThrough(through: Long) {
                if (registration.rules.isNotEmpty() || through <= committed) return
                val request = CheckpointWrite(session, SequenceRange(committed + 1, through), emptyList())
                val status = retryTransient { client.completeWork(contest, generation, id, request) }
                check(status.generationId == generation && status.committedThrough >= through)
                committed = status.committedThrough
                log.atInfo().addKeyValue("generation", generation).addKeyValue("committedThrough", committed)
                    .addKeyValue("lag", status.lag).log("checkpoint_accepted")
            }

            withContestState { apply ->
                var state: ScoringState? = null
                while (true) {
                    retryTransient {
                        client.eventFeed(contest, generation, progress.cursor).collect { frame ->
                            if (frame is WorkerFrame.Update) {
                                state = apply(frame.data)
                                progress.cursor = frame.sequence
                            }
                        }
                    }
                    // The client has verified both the boundary and EOF. Never submit
                    // intermediate standings from a partial replay.
                    val complete = checkNotNull(state)
                    log.atInfo().addKeyValue("generation", generation).addKeyValue("throughSequence", progress.cursor)
                        .addKeyValue("submissions", complete.submissionCount).log("replay_complete")
                    if (registration.scoreboard) {
                        val input = ScoreboardInput(progress.cursor, complete)
                        if (publisher == null) {
                            publisher = launch(Dispatchers.Default) {
                                publishScoreboards(client, contest, generation, id, session, minIntervalMs, input, changes, ::completeThrough)
                            }
                        } else {
                            changes.value = input
                        }
                    } else {
                        completeThrough(progress.cursor)
                    }
                    while (true) {
                        delay(1_000)
                        val latest = discover() ?: continue
                        if (latest.id != generation) return@withContestState
                        if (latest.throughSequence > progress.cursor) break
                    }
                }
            }
        } catch (e: ApiException) {
            if (e.status != 410) throw e
        } finally {
            publisher?.cancelAndJoin()
            replay = null
        }
    }
}
