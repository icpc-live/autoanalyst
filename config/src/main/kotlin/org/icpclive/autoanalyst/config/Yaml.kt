package org.icpclive.autoanalyst.config

import com.sksamuel.hoplite.ConfigFailure
import com.sksamuel.hoplite.ConfigLoaderBuilder
import com.sksamuel.hoplite.DefaultParamMapper
import com.sksamuel.hoplite.ExperimentalHoplite
import com.sksamuel.hoplite.addStreamSource
import com.sksamuel.hoplite.fp.getOrElse
import com.sksamuel.hoplite.yaml.YamlParser
import org.yaml.snakeyaml.Yaml
import org.yaml.snakeyaml.error.MarkedYAMLException
import org.yaml.snakeyaml.nodes.MappingNode
import org.yaml.snakeyaml.nodes.Node
import org.yaml.snakeyaml.nodes.ScalarNode
import org.yaml.snakeyaml.nodes.SequenceNode
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path

@OptIn(ExperimentalHoplite::class)
inline fun <reified T : Any> readYaml(file: Path): T {
    val text = try {
        Files.readString(file)
    } catch (_: IOException) {
        throw ConfigError("$file: cannot read configuration file")
    }
    try {
        val root = Yaml().compose(text.reader())
        if (root !is MappingNode) throw ConfigError("$file: expected a YAML mapping")
        checkKeys(file, root, "")
        return ConfigLoaderBuilder.empty()
            .addDefaultDecoders()
            .addParameterMapper(DefaultParamMapper)
            .addParser("yaml", YamlParser())
            .addStreamSource(text.byteInputStream(), "yaml")
            .withExplicitSealedTypes()
            .strict()
            .build()
            .loadConfig<T>()
            .getOrElse { throw ConfigError("$file: ${it.safeMessage()}") }
    } catch (e: ConfigError) {
        throw e
    } catch (e: MarkedYAMLException) {
        throw ConfigError("$file: invalid YAML at line ${e.problemMark.line + 1}")
    } catch (_: Exception) {
        // YAML and decoder exceptions can include the entire source line.
        throw ConfigError("$file: invalid configuration")
    }
}

// Hoplite would silently keep the last occurrence of a duplicate YAML key.
@PublishedApi
internal fun checkKeys(file: Path, node: Node, prefix: String) {
    if (node.anchor != null) throw ConfigError("$file: YAML anchors are unsupported")
    when (node) {
        is MappingNode -> {
            val seen = mutableSetOf<String>()
            for (entry in node.value) {
                val key = (entry.keyNode as? ScalarNode)?.value ?: throw ConfigError("$file: expected a scalar key")
                if (!seen.add(key)) throw ConfigError("$file: duplicate key $prefix$key")
                checkKeys(file, entry.valueNode, "$prefix$key.")
            }
        }

        is SequenceNode -> node.value.forEachIndexed { i, item -> checkKeys(file, item, "$prefix$i.") }
    }
}

// Keep field paths, never copy rejected values or Hoplite's rendered diagnostics.
@PublishedApi
internal fun ConfigFailure.safeMessage(path: String = ""): String = when (this) {
    is ConfigFailure.MultipleFailures -> failures.list.joinToString(", ") { it.safeMessage(path) }
    is ConfigFailure.DataClassFieldErrors -> errors.list.joinToString(", ") { it.safeMessage(path) }
    is ConfigFailure.ParamFailure -> error.safeMessage(if (path.isEmpty()) "${param.name}" else "$path.${param.name}")
    is ConfigFailure.UnusedPath -> "unknown key ${decodedPath.path.flatten()}"
    is ConfigFailure.UnresolvedSubstitution -> "$path does not support substitutions"
    is ConfigFailure.MissingConfigValue -> "$path is required"
    else -> "invalid value for ${path.ifEmpty { "configuration" }}"
}
