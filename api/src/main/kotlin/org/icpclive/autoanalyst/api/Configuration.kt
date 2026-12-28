package org.icpclive.autoanalyst.api

import org.icpclive.autoanalyst.config.CommonConfig
import org.icpclive.autoanalyst.config.ConfigError
import org.icpclive.autoanalyst.config.loadCommon
import org.icpclive.autoanalyst.config.readYaml
import org.icpclive.autoanalyst.model.v1.validWorkerId
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.time.Duration

internal data class Listener(val port: Int, val host: String = "127.0.0.1")

internal data class DatabaseConfig(
    val name: String,
    val user: String,
    val passwordFile: Path,
    val host: String = "127.0.0.1",
    val port: Int = 5432,
)

internal data class SynchronizationConfig(
    val initialDataTimeout: Duration = Duration.ofSeconds(120),
    val inactivityTimeout: Duration = Duration.ofSeconds(10),
    val consistencyCheckInterval: Duration = Duration.ofSeconds(60),
    val fullReloadInterval: Duration = Duration.ofSeconds(5),
    val workerHeartbeatTimeout: Duration = Duration.ofSeconds(10),
)

internal data class SourceConfig(
    val enabled: Boolean = false,
    val concurrency: Int = 4,
    val retries: Int = 3,
    val allowedOrigins: List<String> = emptyList(),
)

internal data class ApiConfig(
    val sources: SourceConfig = SourceConfig(),
    val internal: Listener = Listener(8100),
    val external: Listener = Listener(8099),
    val shutdownGracePeriod: Duration = Duration.ofSeconds(30),
    val database: DatabaseConfig,
    val requiredWorkers: List<String> = emptyList(),
    val icatDirectory: Path? = null,
    val ingestion: IngestionConfig? = null,
    val synchronization: SynchronizationConfig = SynchronizationConfig(),
)

internal class Secret(val value: String) {
    override fun toString() = "[redacted]"
}

internal class Configuration(
    val common: CommonConfig,
    val api: ApiConfig,
    val databasePassword: Secret,
    val ingestion: Ingestion?,
)

internal fun loadConfiguration(directory: Path): Configuration {
    val root = directory.toAbsolutePath().normalize()
    val common = loadCommon(root)
    val apiFile = root.resolve("api.yaml")
    val api = readYaml<ApiConfig>(apiFile)
    if (api.requiredWorkers.distinct().size != api.requiredWorkers.size || api.requiredWorkers.any { !validWorkerId(it) }) {
        throw ConfigError("$apiFile: requiredWorkers must contain distinct valid worker IDs")
    }
    with(api.sources) {
        if (enabled && api.ingestion == null) throw ConfigError("$apiFile: sources require ingestion")
        if (concurrency !in 1..64 || retries !in 0..100) throw ConfigError("$apiFile: sources.concurrency must be 1..64 and retries 0..100")
        if (allowedOrigins.any { !validSourceOrigin(it) }) throw ConfigError("$apiFile: sources.allowedOrigins must contain HTTP(S) origins")
    }
    with(api.synchronization) {
        for ((name, duration) in mapOf(
            "initialDataTimeout" to initialDataTimeout,
            "inactivityTimeout" to inactivityTimeout,
            "consistencyCheckInterval" to consistencyCheckInterval,
            "fullReloadInterval" to fullReloadInterval,
            "workerHeartbeatTimeout" to workerHeartbeatTimeout,
        )) {
            if (duration < Duration.ofMillis(1) || duration > Duration.ofMillis(Long.MAX_VALUE)) {
                throw ConfigError("$apiFile: synchronization.$name must be at least 1ms and fit in milliseconds")
            }
        }
    }
    fun validateAddress(field: String, host: String, port: Int) {
        if (host.isBlank()) throw ConfigError("$apiFile: $field.host must not be blank")
        if (port !in 1..65535) throw ConfigError("$apiFile: $field.port must be between 1 and 65535")
    }
    validateAddress("internal", api.internal.host, api.internal.port)
    validateAddress("external", api.external.host, api.external.port)
    if (api.internal.port == api.external.port) {
        throw ConfigError("$apiFile: external.port must differ from internal.port")
    }
    if (api.shutdownGracePeriod < Duration.ofMillis(1) || api.shutdownGracePeriod > Duration.ofMillis(Long.MAX_VALUE)) {
        throw ConfigError("$apiFile: shutdownGracePeriod must be a positive duration in milliseconds or longer")
    }

    val database = api.database.let {
        validateAddress("database", it.host, it.port)
        if (it.name.isBlank()) throw ConfigError("$apiFile: database.name must not be blank")
        if (it.user.isBlank()) throw ConfigError("$apiFile: database.user must not be blank")
        it.copy(passwordFile = apiFile.resolveSibling(it.passwordFile).normalize())
    }
    val password = database.let {
        val path = it.passwordFile
        val content = try {
            if (!Files.isRegularFile(path)) throw IOException()
            Files.readString(path).trimEnd('\r', '\n')
        } catch (_: IOException) {
            throw ConfigError("$apiFile: database.passwordFile must point to a readable file")
        }
        if (content.isBlank()) throw ConfigError("$apiFile: database.passwordFile is empty")
        Secret(content)
    }
    val icat = api.icatDirectory?.let {
        val directory = root.resolve(it).normalize()
        if (!Files.isRegularFile(directory.resolve("index.html"))) {
            throw ConfigError("$apiFile: icatDirectory must contain index.html")
        }
        directory
    }
    return Configuration(common, api.copy(database = database, icatDirectory = icat), password, api.ingestion?.load(apiFile, api.sources.enabled))
}
