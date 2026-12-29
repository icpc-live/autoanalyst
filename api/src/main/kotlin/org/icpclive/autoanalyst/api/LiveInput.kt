package org.icpclive.autoanalyst.api

import org.icpclive.autoanalyst.model.SynchronizationStatus
import org.icpclive.autoanalyst.model.v1.ContestMetadata
import org.icpclive.autoanalyst.model.v1.Generation
import org.icpclive.autoanalyst.model.v1.Run
import kotlin.time.Clock
import kotlin.time.Instant
import kotlin.time.TimeSource

internal class Progress {
    private val start = TimeSource.Monotonic.markNow()

    @Volatile
    private var current: SynchronizationStatus? = null

    @Volatile private var mismatchSince: Long? = null

    @Volatile var lastUpdateAt: Instant? = null

    @Volatile var lastSuccessfulCheckAt: Instant? = null

    fun status(): SynchronizationStatus? {
        val elapsed = start.elapsedNow().inWholeMilliseconds
        return current?.copy(
            elapsedMs = elapsed,
            discrepancyAgeMs = mismatchSince?.let { (elapsed - it).coerceAtLeast(0) },
            lastUpdateAt = lastUpdateAt,
            lastSuccessfulCheckAt = lastSuccessfulCheckAt,
        )
    }

    val ready: Boolean get() = current == null || current?.phase == "live"

    @Volatile var historyRestricted = false

    @Volatile var targetId: Long? = null
    val historyReady get() = ready && !historyRestricted

    fun report(phase: String, issues: Set<String> = emptySet(), persistent: Int = 0, failed: Boolean = false) {
        mismatchSince = if (issues.isEmpty()) null else mismatchSince ?: start.elapsedNow().inWholeMilliseconds
        current = SynchronizationStatus(phase, 0, issues.size, issues.take(8), persistent, failed, null)
    }
}

// One coroutine owns this state. A snapshot is private until the source-specific
// proof of completeness succeeds. Subsequent batches advance the same log.
internal class LiveInput(private val store: GenerationStore) {
    private val changes = mutableListOf<Observation>()
    private var metadata: Observation? = null
    val original get() = metadata?.original
    val effective get() = metadata?.data as? ContestMetadata
    val runs = mutableMapOf<String, Run>()
    var generation: Generation? = null
        private set
    var thawed = false
        private set

    fun accept(event: Observation): Boolean {
        when (val data = event.data) {
            is ContestMetadata -> {
                if (effective == data && original == event.original) return false
                val boundary = data.freezeTimeMs
                if (!thawed && boundary != null && boundary < (effective?.freezeTimeMs ?: Long.MAX_VALUE) &&
                    runs.values.any { it != it.visible(boundary, false) }
                ) {
                    // Do not serve a previously readable prefix after a stricter policy arrives.
                    store.progress.report("visibility_changed")
                    error("Freeze moved across observed results")
                }
                metadata = event
                changes.add(event)
            }

            is Run -> {
                val info = checkNotNull(effective)
                val visible = data.visible(info.freezeTimeMs, thawed)
                if (runs.put(visible.id, visible) == visible) return false
                changes.add(event.copy(data = visible, thawed = thawed))
            }
        }
        store.progress.lastUpdateAt = Clock.System.now()
        return true
    }

    fun reconcileThaw(results: Map<String, Run>) {
        if (thawed) return
        thawed = true
        val freeze = effective?.freezeTimeMs ?: return
        for ((id, result) in results) {
            val observed = runs[id] ?: continue
            if (observed.contestTimeMs >= freeze && observed.sameSubmission(result)) accept(Observation(result))
        }
    }

    suspend fun commit() {
        val previous = generation
        generation = if (previous == null) {
            store.stage(changes, thawed).also {
                log.atInfo().addKeyValue("generation", it.id).addKeyValue("throughSequence", it.throughSequence).log("generation_${it.state.name.lowercase()}")
            }
        } else {
            store.append(previous, changes)
        }
        changes.clear()
        if (thawed) store.progress.historyRestricted = false
    }
}

internal fun Run.sameSubmission(other: Run): Boolean = id == other.id && teamId == other.teamId && problemId == other.problemId && contestTimeMs == other.contestTimeMs &&
    languageId == other.languageId && accountId == other.accountId && isHidden == other.isHidden
