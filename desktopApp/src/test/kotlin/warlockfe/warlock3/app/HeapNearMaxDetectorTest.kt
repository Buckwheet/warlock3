package warlockfe.warlock3.app

import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

private fun input(
    seq: Long,
    ts: Long,
    live: Double?,
    max: Double = 1000.0,
) = testDetectorInput(
    seq = seq,
    ts = ts,
    intervalMs = 5000,
    body = buildJsonObject { put("heapMaxMb", max) },
    metrics =
        buildJsonObject {
            if (live == null) put("heap.postGcLiveMb", JsonNull) else put("heap.postGcLiveMb", live)
        },
)

private fun runSeries(
    detector: Detector,
    liveValues: List<Double?>,
    max: Double = 1000.0,
    startSeq: Long = 1,
    tsStepMs: Long = 5000,
): List<TelemetryAlert> {
    val engine = AlertEngine(listOf(detector))
    val events = mutableListOf<TelemetryAlert>()
    liveValues.forEachIndexed { i, v ->
        events += engine.onSample(input(startSeq + i, (startSeq + i) * tsStepMs, v, max))
    }
    return events
}

class HeapNearMaxDetectorTest {
    @Test
    fun `a live set above the fraction raises HEAP_NEAR_MAX as warn`() {
        val verdict = HeapNearMaxDetector().judge(input(1, 5000, 910.0))
        assertNotNull(verdict)
        assertTrue(verdict.bad)
        assertEquals(AlertSeverity.WARN, verdict.severity)
    }

    @Test
    fun `a fraction exactly at the critical fraction is warn, not critical`() {
        val verdict = HeapNearMaxDetector().judge(input(1, 5000, AlertThresholds.HEAP_CRITICAL_FRACTION * 1000.0))!!
        assertEquals(AlertSeverity.WARN, verdict.severity)
    }

    @Test
    fun `a fraction exactly at the near-max fraction is not bad`() {
        val verdict = HeapNearMaxDetector().judge(input(1, 5000, AlertThresholds.HEAP_NEAR_MAX_FRACTION * 1000.0))!!
        assertEquals(false, verdict.bad)
    }

    @Test
    fun `a live set above the critical fraction is critical`() {
        val verdict = HeapNearMaxDetector().judge(input(1, 5000, 960.0))
        assertNotNull(verdict)
        assertTrue(verdict.bad)
        assertEquals(AlertSeverity.CRITICAL, verdict.severity)
    }

    @Test
    fun `a live set below the fraction is silent`() {
        val verdict = HeapNearMaxDetector().judge(input(1, 5000, 500.0))
        assertNotNull(verdict)
        assertEquals(false, verdict.bad)
    }

    @Test
    fun `no GC yet (null post-GC) is silent`() {
        val verdict = HeapNearMaxDetector().judge(input(1, 5000, null))
        assertNull(verdict)
    }

    @Test
    fun `a zero max heap is silent`() {
        val verdict = HeapNearMaxDetector().judge(input(1, 5000, 500.0, max = 0.0))
        assertNull(verdict)
    }

    @Test
    fun `raises once and clears once through the engine`() {
        val values = listOf(910.0, 940.0) + List(5) { 500.0 }
        val events = runSeries(HeapNearMaxDetector(), values)
        assertEquals(1, events.count { it.state == AlertState.RAISED })
        assertEquals(1, events.count { it.state == AlertState.CLEARED })
    }

    @Test
    fun `the detector is registered in defaultDetectors`() {
        assertTrue(defaultDetectors().any { it.code == "HEAP_NEAR_MAX" })
    }
}
