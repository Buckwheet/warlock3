package warlockfe.warlock3.app

import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

private fun input(
    seq: Long,
    lag: Double?,
    frame: Double?,
) = testDetectorInput(
    seq = seq,
    ts = seq * 5000,
    intervalMs = 5000,
    body =
        buildJsonObject {
            if (frame == null) put("frameMaxMs", JsonNull) else put("frameMaxMs", frame)
        },
    metrics =
        buildJsonObject {
            if (lag == null) put("uiLagMs", JsonNull) else put("uiLagMs", lag)
        },
)

private fun runSeries(
    detector: Detector,
    lags: List<Double?>,
    frames: List<Double?>,
): List<TelemetryAlert> {
    val engine = AlertEngine(listOf(detector))
    val events = mutableListOf<TelemetryAlert>()
    lags.forEachIndexed { i, lag -> events += engine.onSample(input(i + 1L, lag, frames[i])) }
    return events
}

class UiFrozenDetectorTest {
    @Test
    fun `a probe lag above the limit raises UI_FROZEN as critical`() {
        val detector = UiFrozenDetector()
        val verdict = detector.judge(input(1, 1500.0, 20.0))
        assertNotNull(verdict)
        assertTrue(verdict.bad)
        assertEquals(AlertSeverity.CRITICAL, verdict.severity)
    }

    @Test
    fun `a small probe lag is silent`() {
        val detector = UiFrozenDetector()
        val verdict = detector.judge(input(1, 20.0, 20.0))
        assertNotNull(verdict)
        assertEquals(false, verdict.bad)
    }

    @Test
    fun `frames over budget for three samples raise UI_FROZEN as warn`() {
        val detector = UiFrozenDetector()
        detector.judge(input(1, null, 300.0))
        detector.judge(input(2, null, 300.0))
        val verdict = detector.judge(input(3, null, 300.0))
        assertNotNull(verdict)
        assertTrue(verdict.bad)
        assertEquals(AlertSeverity.WARN, verdict.severity)
    }

    @Test
    fun `a frame interval exactly equal to the budget counts as over budget`() {
        val detector = UiFrozenDetector()
        detector.judge(input(1, null, AlertThresholds.FRAME_BUDGET_MS))
        detector.judge(input(2, null, AlertThresholds.FRAME_BUDGET_MS))
        val verdict = detector.judge(input(3, null, AlertThresholds.FRAME_BUDGET_MS))
        assertNotNull(verdict)
        assertTrue(verdict.bad)
    }

    @Test
    fun `frames over budget for two samples are silent`() {
        val detector = UiFrozenDetector()
        detector.judge(input(1, null, 300.0))
        val verdict = detector.judge(input(2, null, 300.0))
        assertNotNull(verdict)
        assertEquals(false, verdict.bad)
    }

    @Test
    fun `a null lag and a null frame are silent`() {
        val detector = UiFrozenDetector()
        assertNull(detector.judge(input(1, null, null)))
    }

    @Test
    fun `raises once and clears once through the engine`() {
        val events =
            runSeries(
                UiFrozenDetector(),
                listOf(1500.0, 1500.0, 1500.0) + List(5) { 20.0 },
                listOf(20.0, 20.0, 20.0) + List(5) { 20.0 },
            )
        assertEquals(1, events.count { it.state == AlertState.RAISED })
        assertEquals(1, events.count { it.state == AlertState.CLEARED })
    }

    @Test
    fun `the detector is registered in defaultDetectors`() {
        assertTrue(defaultDetectors().any { it.code == "UI_FROZEN" })
    }
}
