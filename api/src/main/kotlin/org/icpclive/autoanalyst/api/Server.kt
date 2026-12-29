package org.icpclive.autoanalyst.api

import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.serialization.kotlinx.json.json
import io.ktor.server.application.Application
import io.ktor.server.application.ApplicationStopPreparing
import io.ktor.server.application.ApplicationStopped
import io.ktor.server.application.install
import io.ktor.server.engine.connector
import io.ktor.server.engine.embeddedServer
import io.ktor.server.http.content.staticFiles
import io.ktor.server.netty.Netty
import io.ktor.server.plugins.contentnegotiation.ContentNegotiation
import io.ktor.server.response.header
import io.ktor.server.response.respondFile
import io.ktor.server.response.respondText
import io.ktor.server.routing.get
import io.ktor.server.routing.routing
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.time.TimeSource

internal fun serve(config: Configuration, database: Database, store: GenerationStore, follow: (suspend () -> Unit)? = null) {
    val sourceStore = SourceStore(database, config.common.contestId)
    val ready = AtomicBoolean(false)
    val activated = AtomicBoolean(config.ingestion == null && config.api.requiredWorkers.isEmpty())
    val stopped = CompletableDeferred<Unit>()
    val background = AtomicReference<Job?>()
    val stopStarted = AtomicReference<kotlin.time.TimeMark?>()
    val grace = (config.api.shutdownGracePeriod ?: config.common.shutdownGracePeriod).toMillis()
    val listeners = AtomicInteger(2)

    fun start(name: String, address: Listener, routes: Application.() -> Unit) {
        val server = embeddedServer(Netty, configure = {
            connector {
                host = address.host
                port = address.port
            }
            shutdownTimeout = grace
            // Netty waits the full quiet period even on an idle server.
            shutdownGracePeriod = minOf(500L, shutdownTimeout)
        }) {
            monitor.subscribe(ApplicationStopPreparing) {
                stopStarted.updateAndGet { it ?: TimeSource.Monotonic.markNow() }
                ready.set(false)
                background.get()?.cancel()
            }
            monitor.subscribe(ApplicationStopped) {
                log.atInfo().addKeyValue("listener", name).log("listener_stopped")
                if (listeners.decrementAndGet() == 0) {
                    // During SIGTERM the JVM waits for Ktor's hooks, not the main thread.
                    background.get()?.let { job ->
                        val remaining = grace - (stopStarted.get()?.elapsedNow()?.inWholeMilliseconds ?: 0)
                        if (!job.isCompleted) runBlocking { withTimeoutOrNull(remaining) { job.join() } ?: log.warn("background_shutdown_timeout") }
                    }
                    database.close()
                    stopped.complete(Unit)
                }
            }
            routes()
        }
        try {
            server.start(wait = false)
        } catch (e: Exception) {
            log.atError().addKeyValue("listener", name).addKeyValue("port", address.port).log("listener_failed")
            throw e
        }
    }

    start("internal", config.api.internal) {
        install(ContentNegotiation) { json(Json) }
        routing {
            contestApi(config.common.contestId, database, store, config.api.requiredWorkers, sourceStore, config.ingestion?.sources, config.api.synchronization.workerHeartbeatTimeout)
            config.api.icatDirectory?.toFile()?.let { directory ->
                staticFiles("/icat/assets", directory.resolve("assets"))
                val root = "/icat/contests/{contestId}"
                val pages = listOf("files", "status", "scoreboard", "commentary", "timeline", "activity", "teams", "problems", "submissions")
                val details = listOf("teams", "problems", "submissions", "commentary").map { "$it/{id}" }
                for (path in listOf(root, "$root/") + (pages + details).map { "$root/$it" }) {
                    get(path) {
                        call.response.header(HttpHeaders.CacheControl, "no-cache")
                        call.respondFile(directory.resolve("index.html"))
                    }
                }
            }
            get("/health/live") {
                call.respondText("live", ContentType.Text.Plain)
            }
            get("/health/ready") {
                if (ready.get() && activated.get() && store.progress.ready && database.available()) {
                    call.respondText("ready", ContentType.Text.Plain)
                } else {
                    call.respondText("unavailable", ContentType.Text.Plain, HttpStatusCode.ServiceUnavailable)
                }
            }
        }
    }
    start("external", config.api.external) {
        routing { externalRoutes(ExternalCommentary(database, config.common.contestId), store.progress) }
    }
    ready.set(true)
    log.atInfo()
        .addKeyValue("contestId", config.common.contestId)
        .addKeyValue("internalPort", config.api.internal.port)
        .addKeyValue("externalPort", config.api.external.port)
        .log("api_started")

    // Each embedded server owns a JVM shutdown hook and drains its own connections.
    runBlocking {
        val job = launch {
            config.ingestion?.let { ingestion ->
                ingestion.sources?.let { queue ->
                    launch(Dispatchers.IO) { SourceCollector(config.common.contestId, sourceStore, config.api.sources, queue).run(ingestion.settings) }
                }
            }
            follow?.let { launch(Dispatchers.IO) { it() } }
            launch {
                if (config.ingestion != null) {
                    Activation(database, config.common.contestId, config.api.requiredWorkers, config.api.synchronization.workerHeartbeatTimeout)
                        .awaitActive(store.progress)
                    activated.set(true)
                }
            }
        }
        background.set(job)
        if (!ready.get()) job.cancel()
        stopped.await()
    }
}
