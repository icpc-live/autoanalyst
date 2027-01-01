package org.icpclive.autoanalyst.api

import kotlinx.coroutines.runBlocking
import org.flywaydb.core.api.FlywayException
import org.icpclive.autoanalyst.config.ConfigError
import org.icpclive.autoanalyst.config.logStartup
import org.slf4j.LoggerFactory
import java.nio.file.Path
import java.sql.SQLException
import kotlin.system.exitProcess

private const val USAGE = "Usage: api serve --config <directory> [--rebuild-contest] | api validate-config --config <directory>"
internal val log = LoggerFactory.getLogger("autoanalyst.api")

fun main(args: Array<String>) {
    if (args.contentEquals(arrayOf("--help"))) {
        println(USAGE)
        return
    }
    val rebuild = args.size == 4 && args.first() == "serve" && args.last() == "--rebuild-contest"
    if ((!rebuild && args.size != 3) || args[0] !in setOf("serve", "validate-config") || args[1] != "--config" || args[2].isBlank()) {
        System.err.println(USAGE)
        exitProcess(2)
    }
    val config = try {
        loadConfiguration(Path.of(args[2])).also {
            if (rebuild && it.ingestion == null) throw ConfigError("--rebuild-contest requires ingestion.settingsFile")
        }
    } catch (e: ConfigError) {
        log.atError().addKeyValue("error", e.message).log("configuration_invalid")
        exitProcess(2)
    }
    log.atInfo().addKeyValue("contestId", config.common.contestId).log("configuration_valid")
    if (args[0] == "validate-config") return
    config.common.logStartup("api")

    val database = try {
        Database.open(config.api.database, config.databasePassword)
    } catch (e: Exception) {
        val failure = log.atError().addKeyValue("cause", e.javaClass.simpleName)
        val sqlError = generateSequence<Throwable>(e) { it.cause }.filterIsInstance<SQLException>().firstOrNull()
        if (sqlError != null) failure.addKeyValue("sqlState", sqlError.sqlState)
        if (e is FlywayException) {
            failure.log("migration_failed")
            exitProcess(3)
        }
        failure.log("database_startup_failed")
        exitProcess(1)
    }
    log.atInfo().addKeyValue("contestId", config.common.contestId).log("database_ready")
    try {
        database.use {
            val store = GenerationStore(database, config.common.contestId, config.ingestion?.plan ?: Tuning(), rebuild)
            val source = config.ingestion
            val sync = config.api.synchronization
            when (val mode = source?.mode) {
                null -> serve(config, database, store)

                SourceMode.File -> {
                    val generation = runBlocking { store.stage(source.replay()) }
                    log.atInfo().addKeyValue("contestId", config.common.contestId)
                        .addKeyValue("generation", generation.id)
                        .addKeyValue("throughSequence", generation.throughSequence)
                        .log("generation_${generation.state.name.lowercase()}")
                    serve(config, database, store)
                }

                SourceMode.Http -> {
                    store.progress.report("initial_data")
                    serve(config, database, store) { source.followClics(store, sync) }
                }

                is SourceMode.Full -> {
                    store.progress.report("initial_data")
                    serve(config, database, store) { FullReload(store, source.plan, source.sources).follow(mode.source, sync) }
                }
            }
        }
    } catch (_: SynchronizationFailed) {
        exitProcess(4)
    } catch (e: ConfigError) {
        log.atError().addKeyValue("error", e.message).log("ingestion_invalid")
        exitProcess(2)
    } catch (e: Exception) {
        log.atError().addKeyValue("cause", e.javaClass.simpleName).log("api_failed")
        exitProcess(1)
    }
}
