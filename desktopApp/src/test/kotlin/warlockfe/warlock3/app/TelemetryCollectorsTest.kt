package warlockfe.warlock3.app

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class TelemetryCollectorsTest {
    @Test
    fun `registerDefaultCollectors adds no collector series yet`() {
        val registry = MetricRegistry()
        registerDefaultCollectors(registry)
        val snapshot = registry.snapshotJson()
        assertTrue(snapshot.containsKey("telemetryDroppedSeries"))
        assertFalse(snapshot.keys.any { it.startsWith("process.") })
    }

    @Test
    fun `registerDefaultCollectors twice does not duplicate series`() {
        val registry = MetricRegistry()
        registerDefaultCollectors(registry)
        registerDefaultCollectors(registry)
        val snapshot = registry.snapshotJson()
        assertEquals(setOf("telemetryDroppedSeries"), snapshot.keys.toSet())
    }
}
