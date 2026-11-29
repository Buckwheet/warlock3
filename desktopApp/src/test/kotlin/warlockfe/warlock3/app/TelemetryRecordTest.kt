package warlockfe.warlock3.app

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import java.time.Instant
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class TelemetryRecordTest {
    @Test
    fun `telemetryLine writes every header field`() {
        val epochMs = 1_700_000_000_000L
        val line = telemetryLine(123L, 456L, 7L, epochMs, buildJsonObject { put("windows", 2) })
        val parsed = Json.parseToJsonElement(line) as JsonObject
        for (k in listOf("schemaVersion", "pid", "runId", "seq", "tsEpochMs", "tsIso")) {
            assertTrue(parsed.containsKey(k), "missing $k")
        }
        assertEquals(1, parsed["schemaVersion"]!!.jsonPrimitive.content.toInt())
        assertEquals(Instant.ofEpochMilli(epochMs).toString(), parsed["tsIso"]!!.jsonPrimitive.content)
    }

    @Test
    fun `telemetryLine keeps the body and drops a body key that shadows a header`() {
        val body =
            buildJsonObject {
                put("windows", 2)
                put("seq", 99)
            }
        val line = telemetryLine(1L, 2L, 7L, 0L, body)
        val parsed = Json.parseToJsonElement(line) as JsonObject
        assertEquals(2, parsed["windows"]!!.jsonPrimitive.content.toInt())
        assertEquals(7, parsed["seq"]!!.jsonPrimitive.content.toInt())
    }

    @Test
    fun `NaN and infinity are written as JSON null`() {
        val body =
            buildJsonObject {
                put("fps", Double.NaN.toTelemetryJson())
                put("frameMaxMs", Double.POSITIVE_INFINITY.toTelemetryJson())
            }
        val line = telemetryLine(1L, 2L, 3L, 0L, body)
        assertFalse(line.contains("NaN"))
        assertFalse(line.contains("Infinity"))
        val parsed = Json.parseToJsonElement(line) as JsonObject
        assertEquals(JsonNull, parsed["fps"])
        assertEquals(JsonNull, parsed["frameMaxMs"])
    }

    @Test
    fun `a null number is a JSON null key, not zero`() {
        val body =
            buildJsonObject {
                put("gcDeltaCount", (null as Number?).toTelemetryJson())
            }
        val line = telemetryLine(1L, 2L, 3L, 0L, body)
        val parsed = Json.parseToJsonElement(line) as JsonObject
        assertTrue(parsed.containsKey("gcDeltaCount"))
        assertEquals(JsonNull, parsed["gcDeltaCount"])
        assertFalse(parsed["gcDeltaCount"].toString() == "0")
    }

    @Test
    fun `telemetryLine is one line`() {
        val line = telemetryLine(1L, 2L, 3L, 0L, buildJsonObject { put("windows", 2) })
        assertFalse(line.contains('\n'))
    }
}
