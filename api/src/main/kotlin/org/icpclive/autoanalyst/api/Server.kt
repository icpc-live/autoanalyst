package org.icpclive.autoanalyst.api

import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.serialization.kotlinx.json.json
import io.ktor.server.application.Application
import io.ktor.server.application.ApplicationStopPreparing
import io.ktor.server.application.ApplicationStopped
import io.ktor.server.application.install
import io.ktor.server.engine.connector
import io.ktor.server.engine.embeddedServer
import io.ktor.server.netty.Netty
import io.ktor.server.plugins.contentnegotiation.ContentNegotiation
import io.ktor.server.response.respondText
import io.ktor.server.routing.get
import io.ktor.server.routing.routing
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicBoolean

internal fun serve(config: Configuration, database: Database, store: GenerationStore) {
    val ready = AtomicBoolean(false)
    val stopped = CountDownLatch(2)

    fun start(name: String, address: Listener, routes: Application.() -> Unit) {
        val server = embeddedServer(Netty, configure = {
            connector {
                host = address.host
                port = address.port
            }
            shutdownTimeout = config.api.shutdownGracePeriod.toMillis()
            // Netty waits the full quiet period even on an idle server.
            shutdownGracePeriod = minOf(500L, shutdownTimeout)
        }) {
            monitor.subscribe(ApplicationStopPreparing) { ready.set(false) }
            monitor.subscribe(ApplicationStopped) {
                log.atInfo().addKeyValue("listener", name).log("listener_stopped")
                synchronized(stopped) {
                    // During SIGTERM the JVM waits for Ktor's hooks, not the main thread.
                    if (stopped.count == 1L) database.close()
                    stopped.countDown()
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
        install(ContentNegotiation) { json() }
        routing {
            contestApi(config.common.contestId, database, store)
            get("/health/live") {
                call.respondText("live", ContentType.Text.Plain)
            }
            get("/health/ready") {
                if (ready.get() && database.available()) {
                    call.respondText("ready", ContentType.Text.Plain)
                } else {
                    call.respondText("unavailable", ContentType.Text.Plain, HttpStatusCode.ServiceUnavailable)
                }
            }
        }
    }
    start("external", config.api.external) {
        // Only the CLICS commentary routes will be registered on this server.
    }
    ready.set(true)
    log.atInfo()
        .addKeyValue("contestId", config.common.contestId)
        .addKeyValue("internalPort", config.api.internal.port)
        .addKeyValue("externalPort", config.api.external.port)
        .log("api_started")

    // Each embedded server owns a JVM shutdown hook and drains its own connections.
    stopped.await()
}
