package warlockfe.warlock3.app

import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

internal fun testDetectorInput(
    seq: Long,
    ts: Long,
    intervalMs: Long = 5000,
    body: JsonObject = JsonObject(emptyMap()),
    metrics: JsonObject = JsonObject(emptyMap()),
    counters: JsonObject = JsonObject(emptyMap()),
): DetectorInput = DetectorInput(seq, ts, intervalMs, body, metrics, counters)

class DetectorTest {
    @Test
    fun `number reads a numeric primitive`() {
        val obj = buildJsonObject { put("x", 3.0) }
        assertEquals(3.0, obj.number("x"))
    }

    @Test
    fun `number is null for JSON null`() {
        val obj = JsonObject(mapOf("x" to JsonNull))
        assertNull(obj.number("x"))
    }

    @Test
    fun `number is null for a missing key`() {
        val obj = buildJsonObject { put("y", 1.0) }
        assertNull(obj.number("x"))
    }

    @Test
    fun `number is null for a non-numeric string`() {
        val obj = buildJsonObject { put("x", "abc") }
        assertNull(obj.number("x"))
    }

    @Test
    fun `number is null for a null receiver`() {
        assertNull((null as JsonObject?).number("x"))
    }
}
