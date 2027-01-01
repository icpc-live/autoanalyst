package org.icpclive.autoanalyst.config

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import org.slf4j.LoggerFactory
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

private val log = LoggerFactory.getLogger("autoanalyst.process")

// Resolve once from the loaded library, even if the deployment link later changes.
data class InstalledRelease(val application: String, val configuration: String, val liveV3: String, val schema: String, val sha256: String, val component: String)

val installedRelease: InstalledRelease? by lazy {
    val jar = Path.of(CommonConfig::class.java.protectionDomain.codeSource.location.toURI()).toRealPath()
    val file = jar.parent.parent.resolve("release.json")
    if (Files.isRegularFile(jar) && Files.isRegularFile(file)) readYaml<InstalledRelease>(file) else null
}

fun CommonConfig.logStartup(component: String) {
    val event = log.atInfo().addKeyValue("component", component).addKeyValue("contestId", contestId)
    installedRelease?.let {
        event.addKeyValue("application", it.application).addKeyValue("configuration", it.configuration)
            .addKeyValue("liveV3", it.liveV3)
    }
    event.log("process_started")
}

// SIGTERM waits for coroutine cleanup, including session release and Git ref updates.
// The process supervisor enforces the outer deadline even for blocking I/O.
fun <T> CommonConfig.runWithShutdown(block: suspend () -> T): T = runBlocking(Dispatchers.IO) {
    val stopped = CountDownLatch(1)
    val runtime = Runtime.getRuntime()
    val hook = Thread {
        cancel()
        if (stopped.await(shutdownGracePeriod.toMillis(), TimeUnit.MILLISECONDS)) {
            log.info("shutdown_complete")
        } else {
            log.warn("shutdown_timeout")
        }
    }
    runtime.addShutdownHook(hook)
    try {
        block()
    } finally {
        stopped.countDown()
        try {
            runtime.removeShutdownHook(hook)
        } catch (_: IllegalStateException) {
            // Shutdown is already in progress.
        }
    }
}
