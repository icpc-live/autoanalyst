package org.icpclive.autoanalyst.config

import java.net.URI
import java.nio.file.Path
import java.time.DateTimeException
import java.time.Duration
import java.time.ZoneId

class ConfigError(message: String) : Exception(message)

data class CommonConfig(val contestId: String, val apiUrl: String, val timeZone: String, val shutdownGracePeriod: Duration = Duration.ofSeconds(30))

fun loadCommon(directory: Path): CommonConfig {
    val commonFile = directory.resolve("common.yaml")
    val common = readYaml<CommonConfig>(commonFile)
    if (common.shutdownGracePeriod !in Duration.ofMillis(1)..Duration.ofMillis(Long.MAX_VALUE)) {
        throw ConfigError("$commonFile: shutdownGracePeriod must be positive and fit in milliseconds")
    }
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
    return common
}
