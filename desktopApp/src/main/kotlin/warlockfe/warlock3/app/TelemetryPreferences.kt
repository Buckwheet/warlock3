package warlockfe.warlock3.app

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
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
 * Persists [TelemetryPreferences] as JSON beside the other app config. A missing or unreadable
 * file (including corrupt JSON) reads as the all-off defaults so telemetry never starts on its own.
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

            fun flag(name: String): Boolean = (obj[name] as? JsonPrimitive)?.booleanOrNull ?: false
            TelemetryPreferences(
                performanceMetrics = flag("performanceMetrics"),
                interactionTiming = flag("interactionTiming"),
                systemProfile = flag("systemProfile"),
                attachDiagnostics = flag("attachDiagnostics"),
            )
        }.getOrElse { TelemetryPreferences() }
    }

    private fun encode(preferences: TelemetryPreferences): String =
        buildJsonObject {
            put("performanceMetrics", preferences.performanceMetrics)
            put("interactionTiming", preferences.interactionTiming)
            put("systemProfile", preferences.systemProfile)
            put("attachDiagnostics", preferences.attachDiagnostics)
        }.toString()
}
