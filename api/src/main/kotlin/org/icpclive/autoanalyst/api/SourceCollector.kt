package org.icpclive.autoanalyst.api

import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.icpclive.autoanalyst.model.v1.SourceStatus
import org.icpclive.cds.api.MediaType
import org.icpclive.cds.api.RunInfo
import org.icpclive.cds.settings.CDSSettings
import java.util.concurrent.ConcurrentHashMap

// Only the source descriptors enter this queue. No verdicts, database calls
// or network backpressure on the ingestion path, including during replay.
internal class SourceQueue {
    class Job(val id: String, @Volatile var urls: List<String>) {
        val lock = Mutex()
    }

    private val jobs = ConcurrentHashMap<String, Job>()
    val pending = Channel<Job>(Channel.UNLIMITED)

    fun discover(run: RunInfo) {
        if (run.isHidden) return
        val urls = run.sourceFiles.filterIsInstance<MediaType.ZipArchive>().map { it.url }
        if (urls.isEmpty()) return
        val job = Job(run.id.value, urls)
        val previous = jobs.putIfAbsent(job.id, job)
        if (previous == null) pending.trySend(job) else previous.urls = urls
    }

    fun advertised(id: String) = jobs.containsKey(id)

    fun schedule(id: String) {
        jobs[id]?.let { pending.trySend(it) }
    }
}

internal class SourceCollector(
    private val contest: String,
    private val store: SourceStore,
    private val config: SourceConfig,
    private val queue: SourceQueue,
) {
    suspend fun run(settings: CDSSettings) = ArchiveFetcher(settings, config).use { fetcher ->
        coroutineScope {
            repeat(config.concurrency) {
                launch {
                    for (job in queue.pending) {
                        val pause = try {
                            job.lock.withLock { download(job, fetcher) }
                        } catch (e: Exception) {
                            currentCoroutineContext().ensureActive()
                            // A storage outage must not consume the upstream retry budget.
                            log.atWarn().addKeyValue("cause", e.javaClass.simpleName).log("source_storage_failed")
                            3000L
                        }
                        if (pause != null) {
                            launch {
                                delay(pause)
                                queue.schedule(job.id)
                            }
                        }
                    }
                }
            }
        }
    }

    private suspend fun download(job: SourceQueue.Job, fetcher: ArchiveFetcher): Long? {
        val id = job.id
        val state = store.start(id)
        if (state.status != SourceStatus.DOWNLOADING) return null
        val index = state.archives.size
        val urls = job.urls
        val bytes: ByteArray
        val archive = try {
            bytes = fetcher.fetch(urls[index])
            inspectArchive(bytes)
        } catch (e: Exception) {
            currentCoroutineContext().ensureActive()
            val exhausted = state.failures >= config.retries
            store.fail(id, exhausted)
            log.atWarn().addKeyValue("contestId", contest).addKeyValue("submissionId", id)
                .addKeyValue("httpStatus", (e as? SourceHttpError)?.status)
                .addKeyValue("archive", index).addKeyValue("attempt", state.failures + 1)
                .addKeyValue("cause", e.javaClass.simpleName)
                .log(if (exhausted) "source_failed" else "source_retry")
            return if (exhausted) null else 1000L shl minOf(state.failures, 5)
        }
        val complete = index + 1 == urls.size
        store.save(id, state.archives + archive, bytes, complete)
        if (!complete) return 0L
        log.atInfo().addKeyValue("contestId", contest).addKeyValue("submissionId", id).log("source_available")
        return null
    }
}
