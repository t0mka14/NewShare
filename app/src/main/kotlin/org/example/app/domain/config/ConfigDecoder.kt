package org.example.app.domain.config

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.decodeFromJsonElement
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.jsonPrimitive

/**
 * Decodes the remote configuration JSON (§6, Task_Configuration_JSON_Spec.md) into
 * [RemoteConfig].
 *
 * kotlinx.serialization's built-in sealed-class polymorphism matches the `type`
 * discriminator by exact [kotlinx.serialization.SerialName], so the lenient `QUESTIONAIRE`
 * alias (§4, §6.2) cannot be expressed as an annotation on [QuestionnaireTask] without also
 * accepting it as a *re-encoded* value (round-tripping a snapshot would then rewrite
 * `QUESTIONAIRE` back out as `QUESTIONAIRE`, which is wrong once decoded — we always want to
 * normalize forward). Instead this decoder pre-processes the raw JSON tree, rewriting any
 * task's `"type": "QUESTIONAIRE"` to `"type": "QUESTIONNAIRE"` before handing it to the
 * generated deserializer, and returns a warning for every occurrence so the caller can log it
 * (§11: no participant data in logs — task-type strings are not participant data, but the
 * decision of where/how to log is the caller's).
 */
object ConfigDecoder {
    private val json = Json {
        ignoreUnknownKeys = true
        explicitNulls = false
    }

    data class DecodeResult(val config: RemoteConfig, val warnings: List<String>)

    /** @throws kotlinx.serialization.SerializationException on malformed/unrecognized JSON. */
    fun decode(rawJson: String): DecodeResult {
        val root = json.parseToJsonElement(rawJson).let { it as JsonObject }
        val warnings = mutableListOf<String>()
        val normalizedRoot = normalizePatientFieldSettings(normalizeTaskTypeAliases(root, warnings))
        val config = json.decodeFromJsonElement<RemoteConfig>(normalizedRoot)
        return DecodeResult(config.copy(protocols = config.protocols.map { dedupeFields(it, warnings) }), warnings)
    }

    /**
     * Field names key `participant.json` and `${field.<name>}`, so they must be unique per
     * protocol. The web can emit a name twice (a legacy identifier mapped onto a catalogue one
     * that is also listed); the first occurrence wins.
     */
    private fun dedupeFields(protocol: Protocol, warnings: MutableList<String>): Protocol {
        val unique = protocol.patientFields.distinctBy { it.name }
        if (unique.size == protocol.patientFields.size) return protocol
        val dropped = protocol.patientFields.groupBy { it.name }.filterValues { it.size > 1 }.keys
        warnings += "Protocol '${protocol.name}' lists patient field(s) ${dropped.joinToString()} more than once; kept the first."
        return protocol.copy(patientFields = unique)
    }

    private fun normalizeTaskTypeAliases(root: JsonObject, warnings: MutableList<String>): JsonObject {
        val protocols = root["protocols"] as? JsonArray ?: return root
        val newProtocols = JsonArray(
            protocols.map { protocolElement ->
                val protocol = protocolElement as? JsonObject ?: return@map protocolElement
                val tasks = protocol["tasks"] as? JsonArray ?: return@map protocolElement
                val newTasks = JsonArray(
                    tasks.map { taskElement ->
                        val task = taskElement as? JsonObject ?: return@map taskElement
                        val typeValue = task["type"]?.jsonPrimitive?.content
                        if (typeValue == LEGACY_QUESTIONNAIRE_TYPE) {
                            warnings += "Config uses legacy task type '$LEGACY_QUESTIONNAIRE_TYPE'; normalized to 'QUESTIONNAIRE'."
                            JsonObject(task.toMutableMap().apply { put("type", JsonPrimitive("QUESTIONNAIRE")) })
                        } else {
                            task
                        }
                    },
                )
                JsonObject(protocol.toMutableMap().apply { put("tasks", newTasks) })
            },
        )
        return JsonObject(root.toMutableMap().apply { put("protocols", newProtocols) })
    }

    /**
     * A wrongly shaped type setting must never cost the whole config. Such a field loses all its
     * type settings and gets [PatientField.MALFORMED_TYPE], which is shown as plain text and which
     * [ConfigValidator] warns about. A `null` setting counts as absent.
     */
    private fun normalizePatientFieldSettings(root: JsonObject): JsonObject {
        val protocols = root["protocols"] as? JsonArray ?: return root
        val newProtocols = protocols.map { protocolElement ->
            val protocol = protocolElement as? JsonObject ?: return@map protocolElement
            val fields = protocol["patientFields"] as? JsonArray ?: return@map protocolElement
            val newFields = fields.map { if (it is JsonObject) normalizeFieldSettings(it) else it }
            JsonObject(protocol + ("patientFields" to JsonArray(newFields)))
        }
        return JsonObject(root + ("protocols" to JsonArray(newProtocols)))
    }

    private fun normalizeFieldSettings(field: JsonObject): JsonObject {
        val present = JsonObject(field.filterNot { (key, value) -> key in fieldSettingShapes && value is JsonNull })
        val wellFormed = fieldSettingShapes.all { (key, hasShape) -> present[key]?.let(hasShape) ?: true }
        if (wellFormed) return present
        return JsonObject(present - fieldSettingShapes.keys + ("type" to JsonPrimitive(PatientField.MALFORMED_TYPE)))
    }

    private val fieldSettingShapes: Map<String, (JsonElement) -> Boolean> = mapOf(
        "type" to ::isString,
        "display" to ::isString,
        "options" to { options ->
            options is JsonArray && options.all { it is JsonObject && isString(it["value"]) && isString(it["labelKey"]) }
        },
        "min" to ::isNumber,
        "max" to ::isNumber,
        "decimals" to { it is JsonPrimitive && !it.isString && it.booleanOrNull != null },
        "unit" to ::isString,
    )

    private fun isString(element: JsonElement?): Boolean = element is JsonPrimitive && element.isString

    private fun isNumber(element: JsonElement): Boolean =
        element is JsonPrimitive && !element.isString && element.doubleOrNull?.isFinite() == true

    private const val LEGACY_QUESTIONNAIRE_TYPE = "QUESTIONAIRE"
}
