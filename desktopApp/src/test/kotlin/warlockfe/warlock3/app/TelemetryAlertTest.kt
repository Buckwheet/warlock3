package warlockfe.warlock3.app

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class TelemetryAlertTest {
    private fun sampleAlert(
        severity: AlertSeverity = AlertSeverity.WARN,
        state: AlertState = AlertState.RAISED,
    ): TelemetryAlert =
        TelemetryAlert(
            code = "LEAK",
            severity = severity,
            state = state,
            evidence = buildJsonObject { put("mbPerHour", 75.0) },
            suggestion = "Look at the leak",
        )

    @Test
    fun `a raised alert renders code severity state evidence and suggestion`() {
        val json = sampleAlert().toJson()
        assertTrue(json.containsKey("code"))
        assertTrue(json.containsKey("severity"))
        assertTrue(json.containsKey("state"))
        assertTrue(json.containsKey("evidence"))
        assertTrue(json.containsKey("suggestion"))
        assertEquals("warn", (json["severity"] as JsonPrimitive).content)
        assertEquals("raised", (json["state"] as JsonPrimitive).content)
    }

    @Test
    fun `the rendered object has exactly the five documented keys`() {
        val json = sampleAlert().toJson()
        assertEquals(setOf("code", "severity", "state", "evidence", "suggestion"), json.keys)
        assertFalse(json.containsKey("tsEpochMs"))
        assertFalse(json.containsKey("sampleSeq"))
    }

    @Test
    fun `a cleared alert renders state cleared and never raised`() {
        val json = sampleAlert(state = AlertState.CLEARED).toJson()
        assertEquals("cleared", (json["state"] as JsonPrimitive).content)
        assertFalse(json.toString().contains("raised"))
    }

    @Test
    fun `severity is written in lower case`() {
        val text = sampleAlert(severity = AlertSeverity.CRITICAL).toJson().toString()
        assertFalse(text.contains("WARN"))
        assertFalse(text.contains("CRITICAL"))
    }

    @Test
    fun `the growth floor is at least ten points, as the ticket requires`() {
        assertTrue(AlertThresholds.GROWTH_MIN_POINTS >= 10)
    }
}
