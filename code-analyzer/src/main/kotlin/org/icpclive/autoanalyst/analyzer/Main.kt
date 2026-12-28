package org.icpclive.autoanalyst.analyzer

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.icpclive.autoanalyst.client.ApiException
import org.icpclive.autoanalyst.client.AutoAnalystClient
import org.slf4j.LoggerFactory
import java.nio.file.Path
import kotlin.system.exitProcess

internal val log = LoggerFactory.getLogger("autoanalyst.analyzer")
private val commands = setOf("validate-config", "capture", "serve", "drain", "scan", "simulate")

private fun report(task: String, e: Exception) {
    val event = log.atError().addKeyValue("operation", task).addKeyValue("cause", e.javaClass.simpleName)
    if (e is ApiException) event.addKeyValue("status", e.status).addKeyValue("error", e.error?.code)
    event.log("analyzer_failed")
}

private suspend fun run(command: String, config: Configuration) = coroutineScope {
    val history = History(config.settings.repository)
    val collector = Collector(config, history)
    suspend fun capture() {
        val commit = collector.capture()
        log.atInfo().addKeyValue("commit", commit).log("capture_complete")
    }
    if (command == "capture") return@coroutineScope capture()
    AutoAnalystClient(config.common.apiUrl).use { client ->
        suspend fun analyze(mode: Mode) = history.drain(config, mode) { commit, batch ->
            client.submitEdits(config.common.contestId, commit, batch).also {
                log.atInfo().addKeyValue("commit", commit).addKeyValue("count", it.count).log("batch_accepted")
            }
        }
        suspend fun poll(task: String, action: suspend () -> Unit) {
            while (true) {
                try {
                    action()
                } catch (cancel: CancellationException) {
                    throw cancel
                } catch (e: Exception) {
                    report(task, e)
                }
                delay(config.settings.interval.toMillis())
            }
        }
        when (command) {
            "scan" -> analyze(Mode.SCAN)

            "simulate" -> analyze(Mode.SIMULATE)

            "drain" -> analyze(Mode.RESUME)

            else -> {
                launch(Dispatchers.IO) { poll("capture", ::capture) }
                poll("analysis") { analyze(Mode.RESUME) }
            }
        }
    }
}

fun main(args: Array<String>) {
    if (args.size != 3 || args[1] != "--config" || args[0] !in commands) {
        System.err.println("Usage: code-analyzer (${commands.joinToString("|")}) --config <directory>")
        exitProcess(2)
    }
    try {
        val config = configuration(Path.of(args[2]))
        if (args[0] != "validate-config") runBlocking(Dispatchers.IO) { run(args[0], config) }
    } catch (e: Exception) {
        report(args[0], e)
        exitProcess(1)
    }
}
