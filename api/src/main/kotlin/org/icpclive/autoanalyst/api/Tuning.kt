package org.icpclive.autoanalyst.api

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.encodeToJsonElement
import org.icpclive.autoanalyst.adapter.toModel
import org.icpclive.autoanalyst.config.ConfigError
import org.icpclive.autoanalyst.model.v1.ContestMetadata
import org.icpclive.autoanalyst.model.v1.ContestUpdate
import org.icpclive.autoanalyst.model.v1.Result
import org.icpclive.autoanalyst.model.v1.Run
import org.icpclive.cds.InfoUpdate
import org.icpclive.cds.api.ContestInfo
import org.icpclive.cds.tunning.TuningRule
import java.security.MessageDigest
import java.time.Instant

internal data class Observation(
    val data: ContestUpdate,
    val original: ContestMetadata? = data as? ContestMetadata,
    val thawed: Boolean = false,
    val recordedAt: Instant = Instant.now(),
)

internal class Tuning(private val rules: List<TuningRule> = emptyList()) {
    val json = Json { encodeDefaults = true }.encodeToJsonElement(rules).canonical().toString()
    val hash = MessageDigest.getInstance("SHA-256").digest(json.toByteArray()).toHexString()

    fun metadata(info: ContestInfo): Observation {
        // Native rules can reference custom fields that the worker projection omits.
        val tuned = rules.fold(info) { current, rule -> rule.process(current) }
        return Observation(InfoUpdate(tuned).toModel(), InfoUpdate(info).toModel())
    }
}

// Object member order is insignificant. Array order, including rule order, is significant.
private fun JsonElement.canonical(): JsonElement = when (this) {
    is JsonArray -> JsonArray(map { it.canonical() })

    is JsonObject -> JsonObject(
        toSortedMap().mapValues { (key, value) ->
            if (value != JsonNull && key.lowercase() in setOf("password", "credential", "secret", "token", "apikey", "apisecret")) {
                throw ConfigError("Keep credentials outside ingestion.tuningFiles")
            }
            value.canonical()
        },
    )

    is JsonPrimitive -> {
        if (isString && Regex("(?i)https?://[^/\\s]*@|[?&](token|password|secret|credential|api_key)=").containsMatchIn(content)) {
            throw ConfigError("Keep credentials outside ingestion.tuningFiles")
        }
        this
    }
}

internal fun Run.visible(freeze: Long?, thawed: Boolean): Run = if (!thawed && freeze != null && contestTimeMs >= freeze) copy(result = Result.Pending(0.0, false), testedTimeMs = null) else this

internal fun normalize(observations: List<Observation>): List<Observation> {
    require(observations.firstOrNull()?.data is ContestMetadata)
    val freeze = observations.mapNotNull { (it.data as? ContestMetadata)?.freezeTimeMs }.minOrNull()
    var metadata: Observation? = null
    val runs = mutableMapOf<String, Run>()
    return buildList {
        for (observation in observations) {
            when (val data = observation.data) {
                is ContestMetadata -> {
                    if (data != metadata?.data || observation.original != metadata.original) add(observation)
                    metadata = observation
                }

                is Run -> {
                    val visible = data.visible(freeze, observation.thawed)
                    if (runs.put(visible.id, visible) != visible) add(observation.copy(data = visible))
                }
            }
        }
    }
}
