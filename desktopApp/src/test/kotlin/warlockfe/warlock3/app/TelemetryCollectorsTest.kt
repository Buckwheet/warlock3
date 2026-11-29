package warlockfe.warlock3.app

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class TelemetryCollectorsTest {
    @Test
    fun `registerDefaultCollectors adds the process CPU series`() {
        val registry = MetricRegistry()
        registerDefaultCollectors(registry)
        val snapshot = registry.snapshotJson()
        assertTrue(snapshot.containsKey("telemetryDroppedSeries"))
        assertTrue(snapshot.keys.any { it == "process.cpuLoad" })
    }

    @Test
    fun `registerDefaultCollectors twice does not duplicate series`() {
        val registry = MetricRegistry()
        registerDefaultCollectors(registry)
        registerDefaultCollectors(registry)
        val snapshot = registry.snapshotJson()
        assertEquals(setOf("telemetryDroppedSeries", "process.cpuLoad"), snapshot.keys.toSet())
    }
}
