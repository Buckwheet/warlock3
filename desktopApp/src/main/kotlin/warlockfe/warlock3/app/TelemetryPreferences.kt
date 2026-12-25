package warlockfe.warlock3.app

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import java.io.File

/** Granular opt-ins for local telemetry. Every category stays off until the user enables it. */
data class TelemetryPreferences(
    val performanceMetrics: Boolean = false,
    val interactionTiming: Boolean = false,
    val systemProfile: Boolean = false,
    val attachDiagnostics: Boolean = false,
)

/**
 * Persists [TelemetryPreferences] as JSON beside the other app config. A missing, unreadable or
 * malformed file (including corrupt JSON, unknown fields or non-boolean flags) reads as the
 * all-off defaults so telemetry never starts on its own.
 */
class TelemetryPreferencesStore(
    configDir: File,
) {
    private val file = File(configDir, "telemetry-preferences.json")
    private val lock = Any()
    private val state = MutableStateFlow(load())

    val preferences: StateFlow<TelemetryPreferences> = state.asStateFlow()

    fun update(transform: (TelemetryPreferences) -> TelemetryPreferences) {
        synchronized(lock) {
            val next = transform(state.value)
            writeAtomically(file, encode(next))
            state.value = next
        }
    }

    private fun load(): TelemetryPreferences {
        if (!file.isFile) return TelemetryPreferences()
        return runCatching {
            val obj = Json.parseToJsonElement(file.readText()).jsonObject
            require(obj.keys.all { it in FLAG_NAMES }) { "unknown telemetry field" }
            TelemetryPreferences(
                performanceMetrics = flag(obj, "performanceMetrics"),
                interactionTiming = flag(obj, "interactionTiming"),
                systemProfile = flag(obj, "systemProfile"),
                attachDiagnostics = flag(obj, "attachDiagnostics"),
            )
        }.getOrElse { TelemetryPreferences() }
    }

    /**
     * Reads a flag that must be a literal JSON boolean (`true`/`false`). An absent flag is off;
     * any supplied value of another type or spelling throws so [load] falls back to all-off.
     */
    private fun flag(
        obj: JsonObject,
        name: String,
    ): Boolean {
        val element = obj[name] ?: return false
        val primitive = element as? JsonPrimitive
        if (primitive == null || primitive.isString) throw IllegalArgumentException("$name is not a JSON boolean")
        return when (primitive.content) {
            "true" -> true
            "false" -> false
            else -> throw IllegalArgumentException("$name is not a JSON boolean")
        }
    }

    private fun encode(preferences: TelemetryPreferences): String =
        buildJsonObject {
            put("performanceMetrics", preferences.performanceMetrics)
            put("interactionTiming", preferences.interactionTiming)
            put("systemProfile", preferences.systemProfile)
            put("attachDiagnostics", preferences.attachDiagnostics)
        }.toString()

    private companion object {
        val FLAG_NAMES = setOf("performanceMetrics", "interactionTiming", "systemProfile", "attachDiagnostics")
    }
}
