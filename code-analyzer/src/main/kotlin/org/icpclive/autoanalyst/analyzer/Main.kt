package org.icpclive.autoanalyst.analyzer

import kotlinx.coroutines.runBlocking
import org.slf4j.LoggerFactory
import java.nio.file.Path
import kotlin.system.exitProcess

internal val log = LoggerFactory.getLogger("autoanalyst.analyzer")

fun main(args: Array<String>) {
    if (args.size != 3 || args[1] != "--config" || args[0] !in setOf("capture", "validate-config")) {
        System.err.println("Usage: code-analyzer (capture|validate-config) --config <directory>")
        exitProcess(2)
    }
    try {
        val config = configuration(Path.of(args[2]))
        if (args[0] == "capture") {
            val head = runBlocking { Collector(config, History(config.settings.repository)).capture() }
            log.atInfo().addKeyValue("commit", head).log("capture_complete")
        }
    } catch (e: Exception) {
        log.atError().addKeyValue("cause", e.javaClass.simpleName).log("analyzer_failed")
        exitProcess(1)
    }
}
