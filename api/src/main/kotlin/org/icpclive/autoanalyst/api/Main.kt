package org.icpclive.autoanalyst.api

import kotlinx.coroutines.runBlocking
import org.icpclive.cds.plugins.clics.ClicsSettings
import org.icpclive.cds.settings.UrlOrLocalPath
import org.slf4j.LoggerFactory
import java.nio.file.Path
import java.sql.SQLException
import kotlin.system.exitProcess

private const val USAGE = "Usage: api (serve|validate-config) --config <directory>"
internal val log = LoggerFactory.getLogger("autoanalyst.api")

fun main(args: Array<String>) {
    if (args.contentEquals(arrayOf("--help"))) {
        println(USAGE)
        return
    }
    if (args.size != 3 || args[0] !in setOf("serve", "validate-config") || args[1] != "--config" || args[2].isBlank()) {
        System.err.println(USAGE)
        exitProcess(2)
    }
    val config = try {
        loadConfiguration(Path.of(args[2]))
    } catch (e: ConfigError) {
        log.atError().addKeyValue("error", e.message).log("configuration_invalid")
        exitProcess(2)
    }
    log.atInfo().addKeyValue("contestId", config.common.contestId).log("configuration_valid")
    if (args[0] == "validate-config") return

    val database = try {
        Database.open(config.api.database, config.databasePassword)
    } catch (e: Exception) {
        val failure = log.atError().addKeyValue("cause", e.javaClass.simpleName)
        val sqlError = generateSequence<Throwable>(e) { it.cause }.filterIsInstance<SQLException>().firstOrNull()
        if (sqlError != null) failure.addKeyValue("sqlState", sqlError.sqlState)
        failure.log("database_startup_failed")
        exitProcess(1)
    }
    log.atInfo().addKeyValue("contestId", config.common.contestId).log("database_ready")
    try {
        database.use {
            val store = GenerationStore(database, config.common.contestId, config.ingestion?.plan ?: Tuning())
            val source = config.ingestion
            val settings = source?.settings
            if (settings is ClicsSettings && settings.feeds.singleOrNull()?.source is UrlOrLocalPath.Url) {
                if (settings.emulation != null || settings.previousDays.isNotEmpty()) {
                    throw ConfigError("HTTP synchronization requires a single non-emulated contest")
                }
                store.progress.report("initial_data")
                serve(config, database, store) { source.followClics(store, config.api.synchronization) }
            } else {
                if (source != null) {
                    val generation = runBlocking { store.stage(source.replay()) }
                    log.atInfo().addKeyValue("contestId", config.common.contestId)
                        .addKeyValue("generation", generation.id)
                        .addKeyValue("throughSequence", generation.throughSequence)
                        .log("generation_staged")
                }
                serve(config, database, store)
            }
        }
    } catch (e: ConfigError) {
        log.atError().addKeyValue("error", e.message).log("ingestion_invalid")
        exitProcess(2)
    } catch (e: Exception) {
        log.atError().addKeyValue("cause", e.javaClass.simpleName).log("api_failed")
        exitProcess(1)
    }
}
