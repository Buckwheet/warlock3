package warlockfe.warlock3.app

import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

private fun telemetryInput(
    seq: Long,
    dropped: Double,
    errors: Double,
    overheadMs: Double = 0.0,
    intervalMs: Long = 5000,
) = testDetectorInput(
    seq = seq,
    ts = seq * intervalMs,
    intervalMs = intervalMs,
    counters =
        buildJsonObject {
            put("telemetryDropped", dropped)
            put("telemetryErrors", errors)
            put("telemetryOverheadMs", overheadMs)
        },
)

class TelemetryDegradedDetectorTest {
    @Test
    fun `a drop since the last sample raises TELEMETRY_DEGRADED`() {
        val d = TelemetryDegradedDetector()
        d.judge(telemetryInput(1, 0.0, 0.0))
        val verdict = d.judge(telemetryInput(2, 3.0, 0.0))
        assertNotNull(verdict)
        assertTrue(verdict.bad)
        assertEquals("TELEMETRY_DEGRADED", d.code)
    }

    @Test
    fun `an error since the last sample raises TELEMETRY_DEGRADED`() {
        val d = TelemetryDegradedDetector()
        d.judge(telemetryInput(1, 0.0, 0.0))
        val verdict = d.judge(telemetryInput(2, 0.0, 2.0))
        assertNotNull(verdict)
        assertTrue(verdict.bad)
    }

    @Test
    fun `overhead above the budget raises TELEMETRY_DEGRADED`() {
        val d = TelemetryDegradedDetector()
        d.judge(telemetryInput(1, 0.0, 0.0, 0.0))
        val verdict = d.judge(telemetryInput(2, 0.0, 0.0, 60.0))
        assertNotNull(verdict)
        assertTrue(verdict.bad)
    }

    @Test
    fun `flat counters are silent`() {
        val d = TelemetryDegradedDetector()
        d.judge(telemetryInput(1, 0.0, 0.0))
        val verdict = d.judge(telemetryInput(2, 0.0, 0.0, 1.0))
        assertNotNull(verdict)
        assertEquals(false, verdict.bad)
    }

    @Test
    fun `the first sample is silent even when drops are already non-zero`() {
        val d = TelemetryDegradedDetector()
        val verdict = d.judge(telemetryInput(1, 5.0, 2.0))
        assertNotNull(verdict)
        assertEquals(false, verdict.bad)
    }

    @Test
    fun `raises once and clears once through the engine`() {
        val detector = TelemetryDegradedDetector()
        val engine = AlertEngine(listOf(detector))
        val events = mutableListOf<TelemetryAlert>()
        events += engine.onSample(telemetryInput(1, 0.0, 0.0))
        events += engine.onSample(telemetryInput(2, 3.0, 0.0))
        events += engine.onSample(telemetryInput(3, 3.0, 0.0, 1.0))
        events += engine.onSample(telemetryInput(4, 3.0, 0.0, 1.0))
        assertEquals(1, events.count { it.state == AlertState.RAISED })
        assertEquals(1, events.count { it.state == AlertState.CLEARED })
    }

    @Test
    fun `missing counters are not judged`() {
        val d = TelemetryDegradedDetector()
        val verdict = d.judge(testDetectorInput(1, 5000))
        assertNull(verdict)
    }
}
