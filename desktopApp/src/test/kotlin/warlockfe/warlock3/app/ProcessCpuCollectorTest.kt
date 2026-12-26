package warlockfe.warlock3.app

import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonPrimitive
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class ProcessCpuCollectorTest {
    @Test
    fun `the process CPU gauge reads the load as a fraction`() {
        val registry = MetricRegistry()
        registerProcessCpu(registry, read = { 0.37 }, supported = true)
        assertEquals(JsonPrimitive(0.37), registry.read()["process.cpuLoad"])
    }

    @Test
    fun `an unavailable CPU load is JSON null and never 0`() {
        val registry = MetricRegistry()
        registerProcessCpu(registry, read = { null }, supported = true)
        val value = registry.read()["process.cpuLoad"]
        assertEquals(JsonNull, value)
        assertFalse(value is JsonPrimitive && value.content == "0.0")
    }

    @Test
    fun `the processCpu capability is false when the platform has no OS bean`() {
        val registry = MetricRegistry()
        registerProcessCpu(registry, read = { 0.37 }, supported = false)
        assertEquals(JsonPrimitive(false), registry.capabilitiesJson()["processCpu"])
    }

    @Test
    fun `a negative JDK load becomes null`() {
        assertEquals(null, cpuLoadOrNull(-1.0))
        assertEquals(0.0, cpuLoadOrNull(0.0))
    }

    @Test
    fun `process CPU percent scales the load fraction and stays null when unavailable`() {
        assertEquals(25.0, readProcessCpuPct { 0.25 })
        assertEquals(null, readProcessCpuPct { null })
        assertEquals(null, readProcessCpuPct { -1.0 })
        assertEquals(null, readProcessCpuPct { Double.NaN })
        assertEquals(null, readProcessCpuPct { throw IllegalStateException("unsupported") })
    }
}
