package org.icpclive.autoanalyst.katalyzer

import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeoutOrNull
import org.icpclive.autoanalyst.adapter.ScoringState
import org.icpclive.autoanalyst.client.ApiException
import org.icpclive.autoanalyst.client.AutoAnalystClient
import org.icpclive.autoanalyst.model.v1.Scoreboard
import org.icpclive.autoanalyst.model.v1.ScoreboardWrite
import kotlin.time.Clock
import kotlin.time.Instant
import kotlin.time.TimeSource

internal data class ScoreboardInput(val through: Long, val state: ScoringState)

internal class ScoreboardPublisher(
    private val generation: Long,
    private var revision: Long,
    private val minIntervalMs: Long,
    private val send: suspend (Scoreboard) -> Unit,
) {
    private var lastStartMs: Long? = null
    private var through = 0L
    private var minute = -1L

    suspend fun refresh(input: ScoreboardInput, now: Instant, elapsedMs: Long) {
        val last = lastStartMs
        if (last != null && elapsedMs - last < minIntervalMs) return
        val currentMinute = input.state.contestTimeMs(now) / 60_000
        if (input.through == through && currentMinute == minute) return

        val board = input.state.snapshot(generation, input.through, revision + 1, now)
        send(board)
        lastStartMs = elapsedMs
        revision = board.revision
        through = input.through
        minute = currentMinute
    }
}

internal suspend fun publishScoreboards(
    client: AutoAnalystClient,
    contest: String,
    generation: Long,
    worker: String,
    session: String,
    minIntervalMs: Long,
    first: ScoreboardInput,
    changes: StateFlow<ScoreboardInput?>,
    onAccepted: suspend (Long) -> Unit,
) {
    try {
        val previous = retryTransient { client.scoreboard(contest, generation) }
        val publisher = ScoreboardPublisher(generation, previous?.revision ?: 0, minIntervalMs) { snapshot ->
            val request = ScoreboardWrite(worker, session, snapshot)
            val receipt = retryTransient { client.submitScoreboard(contest, request) }
            check(receipt.revision == snapshot.revision && receipt.throughSequence == snapshot.throughSequence)
            log.atInfo().addKeyValue("generation", generation).addKeyValue("revision", snapshot.revision)
                .addKeyValue("throughSequence", snapshot.throughSequence).log("scoreboard_accepted")
            onAccepted(receipt.throughSequence)
        }
        val start = TimeSource.Monotonic.markNow()
        var input = first
        while (true) {
            publisher.refresh(input, Clock.System.now(), start.elapsedNow().inWholeMilliseconds)
            // Keep the latest complete input even if its arrival races the minute timer.
            input = withTimeoutOrNull(250) { changes.first { it != null && it.through > input.through } } ?: input
        }
    } catch (e: ApiException) {
        if (e.status != 410) throw e
        // The generation was retired while a calculation or delivery was in flight.
    }
}
