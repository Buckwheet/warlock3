package warlockfe.warlock3.app

import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonPrimitive
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class OpenHandlesTest {
    @Test
    fun `the open handle count is reported as a number`() {
        val registry = MetricRegistry()
        registerOpenHandles(registry, read = { 42L }, supported = true)
        assertEquals(JsonPrimitive(42.0), registry.read()["process.openHandles"])
        assertEquals(JsonPrimitive(true), registry.capabilitiesJson()["openHandles"])
    }

    @Test
    fun `an OS without the count reads JSON null, never 0`() {
        val registry = MetricRegistry()
        registerOpenHandles(registry, read = { null }, supported = false)
        val value = registry.read()["process.openHandles"]
        assertEquals(JsonNull, value)
        assertFalse(value is JsonPrimitive && value.content == "0.0")
        assertEquals(JsonPrimitive(false), registry.capabilitiesJson()["openHandles"])
    }
}
