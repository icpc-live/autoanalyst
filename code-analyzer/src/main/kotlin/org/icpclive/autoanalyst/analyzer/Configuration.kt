package org.icpclive.autoanalyst.analyzer

import org.icpclive.autoanalyst.config.CommonConfig
import org.icpclive.autoanalyst.config.ConfigError
import org.icpclive.autoanalyst.config.loadCommon
import org.icpclive.autoanalyst.config.readYaml
import java.nio.file.Path
import java.time.Duration

internal data class Settings(
    val source: String,
    val repository: Path,
    val extensions: Map<String, String>,
    val interval: Duration = Duration.ofSeconds(15),
    val localDirectory: Path? = null,
)

internal data class Configuration(val common: CommonConfig, val settings: Settings)

internal fun configuration(root: Path): Configuration {
    val file = root.toAbsolutePath().resolve("code-analyzer/analyzer.yaml")
    val config = readYaml<Settings>(file)
    if (!config.source.matches(Regex("[A-Za-z0-9_-][A-Za-z0-9._-]{0,127}")) || config.interval.toMillis() < 1) throw ConfigError("Invalid source or interval")
    if (config.extensions.isEmpty() || config.extensions.any { (ext, id) -> ext.isBlank() || ext != ext.lowercase() || id.isBlank() }) throw ConfigError("Invalid language extensions")
    val repo = file.resolveSibling(config.repository).normalize()
    val local = config.localDirectory?.let { file.resolveSibling(it).normalize() } ?: throw ConfigError("Missing localDirectory")
    if (repo.startsWith(local) || local.startsWith(repo)) throw ConfigError("Keep repository and team backups separate")
    return Configuration(loadCommon(root), config.copy(repository = repo, localDirectory = local))
}
