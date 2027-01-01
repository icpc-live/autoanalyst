package org.icpclive.autoanalyst.analyzer

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import org.icpclive.autoanalyst.client.ApiException
import org.icpclive.autoanalyst.client.AutoAnalystClient
import org.icpclive.autoanalyst.config.ConfigError
import org.icpclive.autoanalyst.config.logStartup
import org.icpclive.autoanalyst.config.readYaml
import org.icpclive.autoanalyst.config.runWithShutdown
import org.icpclive.autoanalyst.model.v1.MappingAction
import org.icpclive.autoanalyst.model.v1.MappingWrite
import org.slf4j.LoggerFactory
import java.nio.file.Path
import kotlin.system.exitProcess

internal val log = LoggerFactory.getLogger("autoanalyst.analyzer")
private val commands = setOf("validate-config", "capture", "serve", "drain", "scan", "simulate", "map")

private fun report(task: String, e: Exception) {
    val event = log.atError().addKeyValue("operation", task).addKeyValue("cause", e.javaClass.simpleName)
    if (e is ApiException) event.addKeyValue("status", e.status).addKeyValue("error", e.error?.code)
    event.log("analyzer_failed")
}

internal data class MappingCommand(val requestId: String, val decision: MappingWrite)

private suspend fun run(command: String, config: Configuration) = coroutineScope {
    val history = History(config.settings.repository)
    val collector = Collector(config, history)
    suspend fun capture() {
        val commit = collector.capture()
        val ack = history.ack()
        val backlog = if (commit == null || commit == ack) 0 else history.git("rev-list", "--count", "--first-parent", if (ack == null) commit else "$ack..$commit").toInt()
        log.atInfo().addKeyValue("commit", commit).addKeyValue("acknowledged", ack).addKeyValue("pendingBatches", backlog)
            .addKeyValue("usableBytes", history.directory.toFile().usableSpace).log("capture_complete")
    }
    if (command == "capture") return@coroutineScope capture()
    AutoAnalystClient(config.common.apiUrl).use { client ->
        val contest = config.common.contestId
        val seen = mutableSetOf<String>()
        suspend fun analyze(mode: Mode) {
            var inference: Inference? = null
            history.drain(config, mode) { commit, batch ->
                val engine = inference ?: Inference(config.settings, client.problems(contest).associate { it.id to it.label }).also { inference = it }
                client.submitEdits(config.common.contestId, commit, batch).also {
                    for (edit in batch.edits) {
                        if (edit.deleted) continue
                        val key = identity(listOf(ALGORITHM, engine.configHash, edit.teamId, edit.path).joinToString("\u0000"))
                        if (key in seen) continue
                        val guess = engine.guess(edit.teamId, edit.path)
                        val proposal = MappingWrite(edit.teamId, edit.path, MappingAction.INFER, guess.problemId, method = guess.method, algorithmVersion = ALGORITHM, configHash = engine.configHash, evidence = listOf(edit.path))
                        client.mapFile(contest, key, proposal)
                        seen.add(key)
                    }
                    log.atInfo().addKeyValue("commit", commit).addKeyValue("count", it.count).log("batch_accepted")
                }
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
    val count = if (args.firstOrNull() == "map") 4 else 3
    if (args.size != count || args[1] != "--config" || args[0] !in commands) {
        System.err.println("Usage: code-analyzer (${commands.joinToString("|")}) --config <directory> [mapping.yaml]")
        exitProcess(2)
    }
    try {
        val config = configuration(Path.of(args[2]))
        if (args[0] == "map") {
            val command = readYaml<MappingCommand>(Path.of(args[3]))
            config.common.runWithShutdown {
                val revision = AutoAnalystClient(config.common.apiUrl).use { client -> client.mapFile(config.common.contestId, command.requestId, command.decision) }
                log.atInfo().addKeyValue("revision", revision.revision).log("mapping_accepted")
            }
            return
        }
        if (args[0] != "validate-config") {
            config.common.logStartup("code-analyzer")
            config.common.runWithShutdown { run(args[0], config) }
        }
    } catch (e: ConfigError) {
        log.atError().addKeyValue("error", e.message).log("configuration_invalid")
        exitProcess(2)
    } catch (_: CancellationException) {
        log.info("analyzer_stopped")
    } catch (e: Exception) {
        report(args[0], e)
        exitProcess(1)
    }
}
