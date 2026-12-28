package org.icpclive.autoanalyst.api

import kotlinx.serialization.json.Json
import org.icpclive.autoanalyst.config.ConfigError
import org.icpclive.cds.settings.CDSSettings
import org.icpclive.cds.settings.Credential
import org.icpclive.cds.settings.fromFile
import org.icpclive.cds.tunning.TuningRule
import java.nio.file.Files
import java.nio.file.Path

internal data class IngestionConfig(
    val settingsFile: Path,
    val credentialsFile: Path? = null,
    val tuningFiles: List<Path> = emptyList(),
)

internal class Ingestion(val settings: CDSSettings, val tuning: List<TuningRule>, val sources: SourceQueue? = null) {
    val mode = settings.mode()
    val plan = try {
        Tuning(tuning)
    } catch (_: Exception) {
        throw ConfigError("ingestion.tuningFiles must be serializable and contain no credentials")
    }
}

internal fun IngestionConfig.load(apiFile: Path, collectSources: Boolean = false): Ingestion {
    fun <T> read(field: String, file: Path, decode: (Path) -> T): T {
        val path = apiFile.resolveSibling(file).normalize()
        try {
            return decode(path)
        } catch (e: ConfigError) {
            throw e
        } catch (_: Exception) {
            // Native decoders can include credentials and fragments of input in diagnostics.
            throw ConfigError("$apiFile: ingestion.$field is unreadable or invalid ($path)")
        }
    }

    val credentials = credentialsFile?.let { file ->
        read("credentialsFile", file) { Json.decodeFromString<Map<String, String>>(Files.readString(it)) }
    }.orEmpty()
    val settings = read("settingsFile", settingsFile) { path ->
        CDSSettings.fromFile(path) { raw ->
            if (raw.startsWith("\$creds.")) {
                val value = credentials[raw.removePrefix("\$creds.")]
                    ?: throw ConfigError("$path: unresolved credential reference in ingestion.settingsFile")
                Credential(raw, value)
            } else {
                Credential("[redacted]", raw)
            }
        }
    }
    val tuning = tuningFiles.flatMapIndexed { index, file ->
        read("tuningFiles[$index]", file) { Files.newInputStream(it).use(TuningRule::listFromInputStream) }
    }
    return Ingestion(settings, tuning, if (collectSources) SourceQueue() else null)
}
