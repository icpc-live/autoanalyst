package org.icpclive.autoanalyst.api

import java.io.IOException
import java.net.URI
import java.nio.file.Files
import java.nio.file.Path
import java.time.DateTimeException
import java.time.Duration
import java.time.ZoneId

internal data class CommonConfig(val contestId: String, val apiUrl: String, val timeZone: String)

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
)

internal data class ApiConfig(
    val internal: Listener = Listener(8100),
    val external: Listener = Listener(8099),
    val shutdownGracePeriod: Duration = Duration.ofSeconds(30),
    val database: DatabaseConfig,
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

internal class ConfigError(message: String) : Exception(message)

internal fun loadConfiguration(directory: Path): Configuration {
    val root = directory.toAbsolutePath().normalize()
    val commonFile = root.resolve("common.yaml")
    val apiFile = root.resolve("api.yaml")
    val common = readYaml<CommonConfig>(commonFile)
    if (common.contestId.isBlank()) throw ConfigError("$commonFile: contestId must not be blank")
    val uri = runCatching { URI(common.apiUrl) }.getOrNull()
    if (uri?.host == null || uri.scheme !in setOf("http", "https") ||
        uri.userInfo != null || uri.fragment != null || uri.query != null || uri.port !in -1..65535 || uri.port == 0
    ) {
        throw ConfigError("$commonFile: apiUrl must be an HTTP(S) base URL without credentials, query or fragment")
    }
    try {
        ZoneId.of(common.timeZone)
    } catch (_: DateTimeException) {
        throw ConfigError("$commonFile: timeZone must be a valid zone ID")
    }

    val api = readYaml<ApiConfig>(apiFile)
    with(api.synchronization) {
        for ((name, duration) in mapOf(
            "initialDataTimeout" to initialDataTimeout,
            "inactivityTimeout" to inactivityTimeout,
            "consistencyCheckInterval" to consistencyCheckInterval,
            "fullReloadInterval" to fullReloadInterval,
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
    return Configuration(common, api.copy(database = database), password, api.ingestion?.load(apiFile))
}
