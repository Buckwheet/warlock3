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

private fun parseSlowInput(
    seq: Long,
    ts: Long,
    parseP95: Double?,
    dispatchP95: Double?,
) = testDetectorInput(
    seq = seq,
    ts = ts,
    intervalMs = 5000,
    metrics =
        buildJsonObject {
            put(
                "feed.parseMaxMs",
                buildJsonObject {
                    if (parseP95 == null) put("p95", JsonNull) else put("p95", parseP95)
                },
            )
            put(
                "feed.dispatchMaxMs",
                buildJsonObject {
                    if (dispatchP95 == null) put("p95", JsonNull) else put("p95", dispatchP95)
                },
            )
        },
)

class ParseSlowDetectorTest {
    @Test
    fun `a parse p95 above the limit raises PARSE_SLOW`() {
        val verdict = ParseSlowDetector().judge(parseSlowInput(1, 5000, 30.0, 2.0))
        assertNotNull(verdict)
        assertTrue(verdict.bad)
        assertEquals(AlertSeverity.WARN, verdict.severity)
    }

    @Test
    fun `a dispatch p95 above the limit alone raises PARSE_SLOW`() {
        val verdict = ParseSlowDetector().judge(parseSlowInput(1, 5000, 2.0, 30.0))
        assertNotNull(verdict)
        assertTrue(verdict.bad)
    }

    @Test
    fun `p95 below the limit is silent`() {
        val verdict = ParseSlowDetector().judge(parseSlowInput(1, 5000, 5.0, 5.0))
        assertNotNull(verdict)
        assertEquals(false, verdict.bad)
    }

    @Test
    fun `a parse p95 exactly at the limit is not bad`() {
        val verdict = ParseSlowDetector().judge(parseSlowInput(1, 5000, AlertThresholds.PARSE_SLOW_P95_MS, 2.0))!!
        assertEquals(false, verdict.bad)
    }

    @Test
    fun `a dispatch p95 exactly at the limit is not bad`() {
        val verdict = ParseSlowDetector().judge(parseSlowInput(1, 5000, 2.0, AlertThresholds.PARSE_SLOW_P95_MS))!!
        assertEquals(false, verdict.bad)
    }

    @Test
    fun `evidence contains parseP95Ms`() {
        val verdict = ParseSlowDetector().judge(parseSlowInput(1, 5000, 30.0, 2.0))!!
        assertEquals(30.0, (verdict.evidence["parseP95Ms"] as JsonPrimitive).content.toDouble())
    }

    @Test
    fun `no histogram data (both p95 null) is silent`() {
        val verdict = ParseSlowDetector().judge(parseSlowInput(1, 5000, null, null))
        assertNull(verdict)
    }

    @Test
    fun `raises once and clears once through the engine`() {
        val detector = ParseSlowDetector()
        val engine = AlertEngine(listOf(detector))
        val events = mutableListOf<TelemetryAlert>()
        val values = listOf(30.0 to 2.0, 30.0 to 2.0) + List(5) { 2.0 to 2.0 }
        values.forEachIndexed { i, (p, d) ->
            events += engine.onSample(parseSlowInput((i + 1).toLong(), (i + 1) * 5000L, p, d))
        }
        assertEquals(1, events.count { it.state == AlertState.RAISED })
        assertEquals(1, events.count { it.state == AlertState.CLEARED })
    }
}
