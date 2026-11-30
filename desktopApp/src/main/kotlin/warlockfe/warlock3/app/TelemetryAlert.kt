package warlockfe.warlock3.app

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

internal enum class AlertSeverity { INFO, WARN, CRITICAL }

internal enum class AlertState { RAISED, CLEARED }

internal data class TelemetryAlert(
    val code: String,
    val severity: AlertSeverity,
    val state: AlertState,
    val evidence: JsonObject,
    val suggestion: String,
) {
    fun toJson(): JsonObject =
        buildJsonObject {
            put("code", code)
            put("severity", severity.name.lowercase())
            put("state", state.name.lowercase())
            put("evidence", evidence)
            put("suggestion", suggestion)
        }
}
