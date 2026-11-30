package warlockfe.warlock3.app

import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

private fun gcInput(
    seq: Long,
    ts: Long,
    percent: Double?,
) = testDetectorInput(
    seq = seq,
    ts = ts,
    intervalMs = 5000,
    metrics =
        buildJsonObject {
            put(
                "gc.rate",
                buildJsonObject {
                    if (percent == null) put("percentOfInterval", JsonNull) else put("percentOfInterval", percent)
                },
            )
        },
)

class GcThrashDetectorTest {
    @Test
    fun `GC time above the threshold raises GC_THRASH`() {
        val verdict = GcThrashDetector().judge(gcInput(1, 5000, 15.0))
        assertNotNull(verdict)
        assertTrue(verdict.bad)
        assertEquals(AlertSeverity.WARN, verdict.severity)
    }

    @Test
    fun `GC time exactly at the threshold is not above it`() {
        val verdict = GcThrashDetector().judge(gcInput(1, 5000, AlertThresholds.GC_THRASH_PERCENT))
        assertNotNull(verdict)
        assertEquals(false, verdict.bad)
    }

    @Test
    fun `GC time below the threshold is silent`() {
        val verdict = GcThrashDetector().judge(gcInput(1, 5000, 2.0))
        assertNotNull(verdict)
        assertEquals(false, verdict.bad)
    }

    @Test
    fun `a first read with no percentage (JSON null) is silent`() {
        val verdict = GcThrashDetector().judge(gcInput(1, 5000, null))
        assertNull(verdict)
    }

    @Test
    fun `evidence contains percentOfInterval with the sampled value`() {
        val verdict = GcThrashDetector().judge(gcInput(1, 5000, 15.0))!!
        assertEquals(15.0, (verdict.evidence["percentOfInterval"] as JsonPrimitive).content.toDouble())
    }

    @Test
    fun `evidence contains thresholdPercent`() {
        val verdict = GcThrashDetector().judge(gcInput(1, 5000, 15.0))!!
        assertEquals(AlertThresholds.GC_THRASH_PERCENT, (verdict.evidence["thresholdPercent"] as JsonPrimitive).content.toDouble())
    }

    @Test
    fun `raises once and clears once through the engine`() {
        val detector = GcThrashDetector()
        val engine = AlertEngine(listOf(detector))
        val events = mutableListOf<TelemetryAlert>()
        val values = listOf(15.0, 15.0) + List(5) { 2.0 }
        values.forEachIndexed { i, v ->
            events += engine.onSample(gcInput((i + 1).toLong(), (i + 1) * 5000L, v))
        }
        assertEquals(1, events.count { it.state == AlertState.RAISED })
        assertEquals(1, events.count { it.state == AlertState.CLEARED })
    }
}
