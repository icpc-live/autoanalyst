package org.icpclive.autoanalyst.analyzer

import org.icpclive.autoanalyst.config.CommonConfig
import org.icpclive.autoanalyst.config.ConfigError
import org.icpclive.autoanalyst.config.loadCommon
import org.icpclive.autoanalyst.config.readYaml
import java.net.URI
import java.nio.file.Path
import java.time.Duration

internal data class Cds(val baseUrl: String, val user: String? = null, val passwordFile: Path? = null)

internal data class Settings(
    val source: String,
    val repository: Path,
    val extensions: Map<String, String>,
    val interval: Duration = Duration.ofSeconds(15),
    val keywords: Map<String, List<String>> = emptyMap(),
    val decorations: List<String> = emptyList(),
    val teamDecorations: Map<String, List<String>> = emptyMap(),
    val cds: Cds? = null,
    val simulationRate: Double = 1.0,
    val localDirectory: Path? = null,
)

internal data class Configuration(val common: CommonConfig, val settings: Settings)

internal fun configuration(root: Path): Configuration {
    val file = root.toAbsolutePath().resolve("code-analyzer/analyzer.yaml")
    val config = readYaml<Settings>(file)
    if (!config.source.matches(Regex("[A-Za-z0-9_-][A-Za-z0-9._-]{0,127}")) || config.interval.toMillis() < 1) throw ConfigError("Invalid source or interval")
    if (config.extensions.isEmpty() || config.extensions.any { (ext, id) -> ext.isBlank() || ext != ext.lowercase() || id.isBlank() }) throw ConfigError("Invalid language extensions")
    if ((config.keywords.values.flatten() + config.decorations + config.teamDecorations.values.flatten()).any(String::isBlank)) throw ConfigError("Empty keyword or decoration")
    val repo = file.resolveSibling(config.repository).normalize()
    if (config.simulationRate <= 0 || !config.simulationRate.isFinite()) throw ConfigError("Invalid simulation rate")
    val local = config.localDirectory?.let { file.resolveSibling(it).normalize() }
    if ((local == null) == (config.cds == null)) throw ConfigError("Choose localDirectory or cds")
    if (local != null && (repo.startsWith(local) || local.startsWith(repo))) throw ConfigError("Keep repository and team backups separate")
    val cds = config.cds?.let {
        val uri = URI(it.baseUrl)
        if (uri.scheme !in listOf("http", "https") || uri.host == null || uri.userInfo != null || uri.query != null || uri.fragment != null || ((it.user == null) != (it.passwordFile == null))) throw ConfigError("Invalid CDS settings")
        it.copy(passwordFile = it.passwordFile?.let(file::resolveSibling))
    }
    return Configuration(loadCommon(root), config.copy(repository = repo, localDirectory = local, cds = cds))
}
