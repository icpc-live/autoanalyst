package org.icpclive.autoanalyst.katalyzer

import kotlinx.serialization.json.Json
import org.icpclive.autoanalyst.config.CommonConfig
import org.icpclive.autoanalyst.config.ConfigError
import org.icpclive.autoanalyst.config.loadCommon
import org.icpclive.autoanalyst.config.readYaml
import org.icpclive.autoanalyst.model.v1.RuleAssignment
import org.icpclive.autoanalyst.model.v1.WorkerRegistration
import org.icpclive.autoanalyst.model.v1.validWorkerId
import java.nio.file.Path
import java.security.MessageDigest
import java.time.Duration
import java.util.UUID

internal data class RuleConfig(val type: String, val version: String, val settings: Map<String, String> = emptyMap()) {
    fun assignment(): RuleAssignment {
        val canonical = Json.encodeToString<Map<String, String>>(settings.toSortedMap())
        val hash = MessageDigest.getInstance("SHA-256").digest(canonical.toByteArray()).toHexString()
        return RuleAssignment(type, version, hash)
    }
}

internal data class WorkerConfig(val scoreboard: Boolean, val rules: List<RuleConfig> = emptyList(), val scoreboardMinInterval: Duration = Duration.ofSeconds(2))

internal data class Configuration(val common: CommonConfig, val registration: WorkerRegistration, val scoreboardMinIntervalMs: Long)

internal fun loadConfiguration(directory: Path, id: String, replace: String?): Configuration {
    if (!validWorkerId(id)) throw ConfigError("Invalid worker ID")
    val root = directory.toAbsolutePath().normalize()
    val common = loadCommon(root)
    val file = root.resolve("workers").resolve("$id.yaml")
    val worker = readYaml<WorkerConfig>(file)
    val registration = WorkerRegistration(id, UUID.randomUUID().toString(), worker.scoreboard, worker.rules.map { it.assignment() }, replace)
    if (!registration.valid()) throw ConfigError("$file: check duplicate rule types, versions and replacement session ID")
    if (worker.scoreboardMinInterval !in Duration.ZERO..Duration.ofMillis(Long.MAX_VALUE)) {
        throw ConfigError("$file: scoreboardMinInterval must be nonnegative and fit in milliseconds")
    }
    return Configuration(common, registration, worker.scoreboardMinInterval.toMillis())
}
