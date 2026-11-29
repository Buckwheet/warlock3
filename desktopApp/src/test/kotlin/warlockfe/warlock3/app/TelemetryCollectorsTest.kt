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
        assertTrue(snapshot.keys.any { it == "threads.topCpu" })
        assertTrue(snapshot.keys.any { it == "heap.postGcLiveMb" })
    }

    @Test
    fun `registerDefaultCollectors twice does not duplicate series`() {
        val registry = MetricRegistry()
        registerDefaultCollectors(registry)
        registerDefaultCollectors(registry)
        val snapshot = registry.snapshotJson()
        assertEquals(
            setOf(
                "telemetryDroppedSeries",
                "process.cpuLoad",
                "threads.topCpu",
                "gc.pauseMs",
                "heap.postGcLiveMb",
                "heap.postGcLiveHistoryMb",
                "process.committedMb",
                "process.offHeapGapMb",
                "buffers.direct.capacityMb",
                "buffers.direct.count",
                "buffers.mapped.capacityMb",
                "buffers.mapped.count",
                "threads.total",
                "threads.byGroup",
                "process.openHandles",
                "gc.rate",
            ),
            snapshot.keys.toSet(),
        )
    }
}
