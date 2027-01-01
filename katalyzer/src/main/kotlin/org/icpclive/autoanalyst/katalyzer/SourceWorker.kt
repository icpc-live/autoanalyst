package org.icpclive.autoanalyst.katalyzer

import kotlinx.coroutines.delay
import org.icpclive.autoanalyst.client.ApiException
import org.icpclive.autoanalyst.client.AutoAnalystClient
import org.icpclive.autoanalyst.model.v1.AnalysisHistoryRequest
import org.icpclive.autoanalyst.model.v1.AnalysisWrite
import org.icpclive.autoanalyst.model.v1.CheckpointWrite
import org.icpclive.autoanalyst.model.v1.Generation
import org.icpclive.autoanalyst.model.v1.ResultRef
import org.icpclive.autoanalyst.model.v1.RuleAssignment
import org.icpclive.autoanalyst.model.v1.RuleCompletion
import org.icpclive.autoanalyst.model.v1.SequenceRange
import org.icpclive.autoanalyst.model.v1.SourceStatus
import org.icpclive.autoanalyst.model.v1.WorkerFrame
import org.icpclive.autoanalyst.model.v1.WorkerProgress
import java.io.IOException
import java.util.zip.ZipException
import kotlin.time.TimeSource

private const val BATCH_SIZE = 8

private fun WorkerProgress.covers(sequence: Long) = sequence <= headSequence &&
    incomplete.none { sequence in it.fromSequence..it.throughSequence }

internal class FixQueue {
    private data class Pending(val task: FixTask, val due: Long)
    private val pending = mutableMapOf<String, Pending>()

    fun replace(id: String, task: FixTask?, due: Long = 0) {
        if (task == null) pending.remove(id) else pending[id] = Pending(task, due)
    }

    // A busy replay must yield to newly observed acceptances and corrections.
    fun ready(now: Long) = pending.values.filter { it.due <= now }.map { it.task }.sortedByDescending { it.sequence }

    fun completed(head: Long, progress: WorkerProgress?): List<SequenceRange> = buildList {
        val blocked = pending.values.map { it.task.sequence }.toSortedSet()
        val missing = progress?.incomplete.orEmpty() + SequenceRange((progress?.headSequence ?: 0) + 1, head)
        for (range in missing) {
            var start = range.fromSequence
            val end = minOf(range.throughSequence, head)
            if (start > end) continue
            for (seq in blocked.subSet(start, end + 1)) {
                if (start < seq) add(SequenceRange(start, seq - 1))
                start = seq + 1
            }
            if (start <= end) add(SequenceRange(start, end))
        }
    }
}

internal class SourceWorker(
    private val client: AutoAnalystClient,
    private val contest: String,
    private val worker: String,
    private val session: String,
    private val generation: Long,
    private val rule: RuleAssignment,
) {
    private val clock = TimeSource.Monotonic.markNow()
    private fun now() = clock.elapsedNow().inWholeMilliseconds

    suspend fun run(initial: WorkerProgress?, discover: suspend () -> Generation?, received: (Long) -> Unit) {
        val history = retryTransient { client.analysisHistory(contest, generation, worker, AnalysisHistoryRequest(session, rule)) }
        val cache = history.reusable.associate { (subject, key, candidates) -> (subject to key) to candidates }.toMutableMap()
        val known = history.reusable.filter { it.candidates.isNotEmpty() }.mapTo(mutableSetOf()) { it.subject }
        val receipts = history.receipts.toMutableSet()
        val index = FixIndex()
        val queue = FixQueue()
        var cursor = 0L
        var progress = initial
        var refresh = true
        while (true) {
            if (refresh) {
                retryTransient {
                    client.eventFeed(contest, generation, cursor).collect { frame ->
                        if (frame is WorkerFrame.Update) {
                            index.apply(frame) { id, task ->
                                val needed = task?.takeIf { job ->
                                    initial?.covers(job.sequence) != true && (job.previous != null || job.subject in known) && ResultRef(job.sequence, job.subject) !in receipts
                                }
                                queue.replace(id, needed)
                            }
                            cursor = frame.sequence
                            received(cursor)
                        }
                    }
                }
            }
            val ready = queue.ready(now())
            var advanced = false
            for (task in ready.take(BATCH_SIZE)) {
                var wait = 1000L
                try {
                    val result = SmallFixAfterAccepted.evaluate(
                        task,
                        rule,
                        cursor,
                        cache,
                        manifest = { id ->
                            client.submissionFiles(contest, id, generation).also {
                                if (it.status == SourceStatus.FAILED || it.status == SourceStatus.UNAVAILABLE) wait = 30000L
                            }
                        },
                        archive = { id, ordinal -> client.submissionArchive(contest, id, ordinal, generation) },
                    )
                    if (result == null) {
                        queue.replace(task.current.id, task, now() + wait)
                        continue
                    }
                    val ref = retryTransient { client.submitAnalysis(contest, generation, AnalysisWrite(worker, session, result)) }
                    check(ref == ResultRef(task.sequence, task.subject))
                    receipts.add(ref)
                    result.inputKey?.let { cache[task.subject to it] = result.candidates }
                    if (result.candidates.isNotEmpty()) known.add(task.subject)
                    queue.replace(task.current.id, null)
                } catch (e: ApiException) {
                    if (e.error?.code == "input_advanced") {
                        advanced = true
                        break
                    }
                    if (e.status != 404 && e.status !in 500..599) throw e
                    queue.replace(task.current.id, task, now() + wait)
                } catch (e: IOException) {
                    log.atWarn().addKeyValue("subject", task.subject).addKeyValue("cause", e.javaClass.simpleName).log("source_analysis_deferred")
                    queue.replace(task.current.id, task, now() + if (e is ZipException) 30000L else wait)
                }
            }

            val ranges = queue.completed(cursor, progress)
            for (range in ranges.take(BATCH_SIZE)) {
                val refs = receipts.filter { it.sequence in range.fromSequence..range.throughSequence }
                val write = CheckpointWrite(session, range, listOf(RuleCompletion(rule.ruleId, refs)))
                progress = retryTransient { client.completeWork(contest, generation, worker, write) }
                log.atInfo().addKeyValue("generation", generation).addKeyValue("committedThrough", progress.committedThrough)
                    .addKeyValue("sessionId", session).addKeyValue("resultsByRule", mapOf(rule.ruleId to refs.size))
                    .addKeyValue("lag", progress.lag).log("checkpoint_accepted")
            }
            if (!advanced && ready.size <= BATCH_SIZE && ranges.size <= BATCH_SIZE) delay(1000)
            val latest = discover() ?: return
            if (latest.id != generation) return
            refresh = latest.throughSequence > cursor
        }
    }
}
