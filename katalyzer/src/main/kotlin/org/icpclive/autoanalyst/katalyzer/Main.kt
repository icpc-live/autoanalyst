package org.icpclive.autoanalyst.katalyzer

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import org.icpclive.autoanalyst.client.ApiException
import org.icpclive.autoanalyst.client.AutoAnalystClient
import org.icpclive.autoanalyst.config.ConfigError
import org.slf4j.LoggerFactory
import java.nio.file.Path
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.system.exitProcess

internal val log = LoggerFactory.getLogger("autoanalyst.katalyzer")
private const val USAGE = "Usage: katalyzer (serve|validate-config) --config <directory> --worker <id> [--replace-session <id>]\n       katalyzer (recompute|validate-config) --config <job.yaml>"

fun main(args: Array<String>) {
    if (args.contentEquals(arrayOf("--help"))) {
        println(USAGE)
        return
    }
    if (args.size == 3 && args[0] in setOf("recompute", "validate-config") && args[1] == "--config" && args[2].isNotBlank()) {
        exitProcess(recomputeCommand(Path.of(args[2]), args[0] == "validate-config"))
    }
    if (args.size !in setOf(5, 7) || args[0] !in setOf("serve", "validate-config") ||
        args[1] != "--config" || args[2].isBlank() || args[3] != "--worker" ||
        (args.size == 7 && args[5] != "--replace-session")
    ) {
        System.err.println(USAGE)
        exitProcess(2)
    }
    val config = try {
        loadConfiguration(Path.of(args[2]), args[4], args.getOrNull(6))
    } catch (e: ConfigError) {
        log.atError().addKeyValue("error", e.message).log("configuration_invalid")
        exitProcess(2)
    }
    log.atInfo().addKeyValue("workerId", config.registration.workerId).log("configuration_valid")
    if (args[0] == "validate-config") return

    val stopped = CountDownLatch(1)
    try {
        runBlocking {
            Runtime.getRuntime().addShutdownHook(
                Thread {
                    cancel()
                    stopped.await(5, TimeUnit.SECONDS)
                },
            )
            try {
                AutoAnalystClient(config.common.apiUrl).use { client ->
                    Worker(client, config.common.contestId, config.registration, config.scoreboardMinIntervalMs, config.rules).run()
                }
            } finally {
                stopped.countDown()
            }
        }
    } catch (_: CancellationException) {
        log.info("worker_stopped")
    } catch (e: Exception) {
        val failure = log.atError().addKeyValue("cause", e.javaClass.simpleName)
        if (e is ApiException) failure.addKeyValue("status", e.status).addKeyValue("error", e.error?.code)
        failure.log("worker_failed")
        exitProcess(1)
    }
}
