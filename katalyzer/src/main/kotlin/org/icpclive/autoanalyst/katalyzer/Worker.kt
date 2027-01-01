package org.icpclive.autoanalyst.katalyzer

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.icpclive.autoanalyst.adapter.ScoringState
import org.icpclive.autoanalyst.adapter.withContestState
import org.icpclive.autoanalyst.client.ApiException
import org.icpclive.autoanalyst.client.AutoAnalystClient
import org.icpclive.autoanalyst.client.IncompleteFeed
import org.icpclive.autoanalyst.model.v1.AnalysisWrite
import org.icpclive.autoanalyst.model.v1.CheckpointWrite
import org.icpclive.autoanalyst.model.v1.GenerationState
import org.icpclive.autoanalyst.model.v1.ResultRef
import org.icpclive.autoanalyst.model.v1.RuleCompletion
import org.icpclive.autoanalyst.model.v1.SequenceRange
import org.icpclive.autoanalyst.model.v1.WorkerFrame
import org.icpclive.autoanalyst.model.v1.WorkerHeartbeat
import org.icpclive.autoanalyst.model.v1.WorkerRegistration
import java.io.IOException
import java.util.concurrent.ConcurrentLinkedQueue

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
    private val rules: List<ConfiguredRule> = emptyList(),
) {
    init {
        require(registration.rules == rules.map { it.assignment })
    }

    private val id = registration.workerId
    private var replay: Replay? = null

    suspend fun run() {
        val session = retryTransient {
            currentCoroutineContext().ensureActive()
            // Ownership becomes visible before the reply arrives. Finish this bounded
            // request so shutdown can release the exact session. Backoff stays cancellable.
            withContext(NonCancellable) { client.register(contest, registration) }
        }.sessionId
        try {
            currentCoroutineContext().ensureActive()
            log.atInfo().addKeyValue("workerId", id).addKeyValue("sessionId", session).log("worker_registered")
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
            val source = rules.singleOrNull()?.takeIf { it.rule == SmallFixAfterAccepted }
            if (source != null) {
                val worker = SourceWorker(client, contest, id, session, generation, source.assignment)
                worker.run(previous?.takeIf { it.generationId == generation }, { discover() }) { progress.cursor = it }
                return@coroutineScope
            }
            val resume = previous?.takeIf { it.generationId == generation }?.committedThrough ?: 0L
            var committed = resume
            val engine = rules.takeIf { it.isNotEmpty() }?.let { RuleEngine(it, resume) }
            val receipts = registration.rules.associate { it.ruleId to ConcurrentLinkedQueue<ResultRef>() }

            // Replay appends accepted receipts in input order. The scoreboard
            // publisher only consumes the prefix covered by its accepted snapshot.
            suspend fun completeThrough(through: Long) {
                if (through <= committed) return
                val declarations = receipts.map { (rule, pending) ->
                    RuleCompletion(rule, pending.takeWhile { it.sequence <= through })
                }
                val request = CheckpointWrite(session, SequenceRange(committed + 1, through), declarations)
                val status = retryTransient { client.completeWork(contest, generation, id, request) }
                check(status.generationId == generation && status.committedThrough >= through)
                committed = status.committedThrough
                for (pending in receipts.values) {
                    while ((pending.peek()?.sequence ?: Long.MAX_VALUE) <= committed) pending.remove()
                }
                log.atInfo().addKeyValue("generation", generation).addKeyValue("committedThrough", committed)
                    .addKeyValue("sessionId", session).addKeyValue("resultsByRule", declarations.associate { it.ruleId to it.results.size })
                    .addKeyValue("lag", status.lag).log("checkpoint_accepted")
            }

            withContestState { apply ->
                var state: ScoringState? = null
                while (true) {
                    retryTransient {
                        client.eventFeed(contest, generation, progress.cursor).collect { frame ->
                            if (frame is WorkerFrame.Update) {
                                val next = apply(frame.data)
                                state = next
                                for (outcome in engine?.apply(frame, next).orEmpty()) {
                                    val write = AnalysisWrite(id, session, outcome)
                                    val ref = retryTransient { client.submitAnalysis(contest, generation, write) }
                                    check(ref == ResultRef(frame.sequence, outcome.subject))
                                    receipts.getValue(outcome.rule.ruleId).add(ref)
                                }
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
