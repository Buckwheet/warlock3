package warlockfe.warlock3.app

import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

private fun stallInput(
    seq: Long,
    ts: Long,
    stream: Double?,
    feed: Double?,
) = testDetectorInput(
    seq = seq,
    ts = ts,
    intervalMs = 5000,
    metrics =
        buildJsonObject {
            if (stream != null) put("stream.stalls", stream)
            if (feed != null) put("feed.stalls", feed)
        },
)

class StallBurstDetectorTest {
    @Test
    fun `a burst of stalls above the limit in one interval raises STALL_BURST`() {
        val d = StallBurstDetector()
        d.judge(stallInput(1, 5000, 0.0, 0.0))
        val verdict = d.judge(stallInput(2, 10000, 4.0, 2.0))
        assertNotNull(verdict)
        assertTrue(verdict.bad)
        assertEquals(AlertSeverity.WARN, verdict.severity)
    }

    @Test
    fun `a few stalls below the limit are silent`() {
        val d = StallBurstDetector()
        d.judge(stallInput(1, 5000, 0.0, 0.0))
        val verdict = d.judge(stallInput(2, 10000, 1.0, 1.0))
        assertNotNull(verdict)
        assertEquals(false, verdict.bad)
    }

    @Test
    fun `a delta exactly equal to the limit is not bad`() {
        val d = StallBurstDetector()
        d.judge(stallInput(1, 5000, 0.0, 0.0))
        val verdict = d.judge(stallInput(2, 10000, AlertThresholds.STALL_BURST_PER_INTERVAL.toDouble(), 0.0))!!
        assertEquals(false, verdict.bad)
    }

    @Test
    fun `the first sample is silent (baseline)`() {
        val d = StallBurstDetector()
        assertNull(d.judge(stallInput(1, 5000, 10.0, 10.0)))
    }

    @Test
    fun `missing counters are silent`() {
        val d = StallBurstDetector()
        d.judge(stallInput(1, 5000, 0.0, 0.0))
        assertNull(d.judge(stallInput(2, 10000, null, 5.0)))
        assertNull(d.judge(stallInput(3, 15000, 5.0, null)))
    }

    @Test
    fun `raises once and clears once through the engine`() {
        val detector = StallBurstDetector()
        val engine = AlertEngine(listOf(detector))
        val events = mutableListOf<TelemetryAlert>()
        val samples = listOf(0.0, 6.0, 6.0, 6.0, 6.0, 6.0)
        samples.forEachIndexed { i, total ->
            events += engine.onSample(stallInput((i + 1).toLong(), (i + 1) * 5000L, total, 0.0))
        }
        assertEquals(1, events.count { it.state == AlertState.RAISED })
        assertEquals(1, events.count { it.state == AlertState.CLEARED })
    }
}
