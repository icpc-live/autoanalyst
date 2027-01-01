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

internal data class RuleConfig(val type: String, val version: String, val settings: Map<String, String> = emptyMap())

internal data class ConfiguredRule(val assignment: RuleAssignment, val rule: Rule)

private class Settings(private val path: String, private val values: Map<String, String>) {
    val effective = sortedMapOf<String, String>()

    fun threshold(name: String, default: Int): Int {
        val value = values[name] ?: default.toString()
        val number = value.toIntOrNull()?.takeIf { it >= 0 }
            ?: throw ConfigError("$path.settings.$name must be a nonnegative integer")
        effective[name] = number.toString()
        return number
    }

    fun checkKeys() {
        if (values.keys.any { it !in effective }) throw ConfigError("$path.settings contains an unknown setting")
    }
}

private val factories = mapOf<String, (Settings) -> Rule>(
    "SmallFixAfterAccepted" to { SmallFixAfterAccepted },
    "ContestStatusTransitions" to { ContestStatusTransitions },
    "AllProblemsSolved" to { Milestone.PROBLEMS },
    "AllTeamsSolvedOneProblem" to { Milestone.TEAMS },
    "RejectedSubmissions" to { RejectedSubmissions(it.threshold("normalRankThreshold", 10)) },
    "ProblemFirstSolved" to { ProblemFirstSolved },
    "RankingChange" to { settings ->
        RankingChange(settings.threshold("breakingPrioRanks", 5), settings.threshold("normalPrioRanks", 10))
    },
    "RankPredictor" to { settings ->
        val threshold = settings.threshold("rankThreshold", 10)
        RankPredictor(threshold, settings.threshold("freezeRankThreshold", threshold))
    },
)

internal fun RuleConfig.configure(path: String): ConfiguredRule {
    val factory = factories[type] ?: throw ConfigError("$path.type is not a supported rule")
    if (version != "v1") throw ConfigError("$path.version must be v1")
    val options = Settings(path, settings)
    val rule = factory(options)
    options.checkKeys()
    if (rule is RankingChange && rule.breaking > rule.normal) {
        throw ConfigError("$path.settings.breakingPrioRanks cannot exceed normalPrioRanks")
    }
    val canonical = Json.encodeToString<Map<String, String>>(options.effective)
    val hash = MessageDigest.getInstance("SHA-256").digest(canonical.toByteArray()).toHexString()
    return ConfiguredRule(RuleAssignment(type, version, hash), rule)
}

internal data class WorkerConfig(val scoreboard: Boolean, val rules: List<RuleConfig> = emptyList(), val scoreboardMinInterval: Duration = Duration.ofSeconds(2))

internal data class Configuration(val common: CommonConfig, val registration: WorkerRegistration, val scoreboardMinIntervalMs: Long, val rules: List<ConfiguredRule>)

internal fun loadConfiguration(directory: Path, id: String, replace: String?): Configuration {
    if (!validWorkerId(id)) throw ConfigError("Invalid worker ID")
    val root = directory.toAbsolutePath().normalize()
    val common = loadCommon(root)
    val file = root.resolve("workers").resolve("$id.yaml")
    val worker = readYaml<WorkerConfig>(file)
    val rules = worker.rules.mapIndexed { index, rule -> rule.configure("$file: rules[$index]") }
    if (rules.any { it.rule == SmallFixAfterAccepted } && (worker.scoreboard || rules.size != 1)) {
        throw ConfigError("$file: run SmallFixAfterAccepted in a separate worker with scoreboard: false")
    }
    val registration = WorkerRegistration(id, UUID.randomUUID().toString(), worker.scoreboard, rules.map { it.assignment }, replace)
    if (!registration.valid()) throw ConfigError("$file: check duplicate rule types, versions and replacement session ID")
    if (worker.scoreboardMinInterval !in Duration.ZERO..Duration.ofMillis(Long.MAX_VALUE)) {
        throw ConfigError("$file: scoreboardMinInterval must be nonnegative and fit in milliseconds")
    }
    return Configuration(common, registration, worker.scoreboardMinInterval.toMillis(), rules)
}
