package warlockfe.warlock3.app

import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

private fun byGroupMetrics(counts: Map<String, Double?>): JsonObject =
    buildJsonObject {
        put(
            "threads.byGroup",
            JsonObject(counts.mapValues { (_, v) -> if (v == null) JsonNull else JsonPrimitive(v) }),
        )
    }

private fun threadsInput(
    seq: Long,
    ts: Long,
    metrics: JsonObject,
) = testDetectorInput(seq = seq, ts = ts, intervalMs = 5000, metrics = metrics)

private fun judgeAt(
    detector: Detector,
    points: List<Pair<Long, Map<String, Double?>>>,
): Verdict? {
    var verdict: Verdict? = null
    points.forEachIndexed { i, (ts, counts) -> verdict = detector.judge(threadsInput(i + 1L, ts, byGroupMetrics(counts))) }
    return verdict
}

private fun runThreadsSeries(
    detector: Detector,
    counts: List<Map<String, Double?>>,
    startSeq: Long = 1,
    tsStepMs: Long = 5000,
): List<TelemetryAlert> {
    val engine = AlertEngine(listOf(detector))
    val events = mutableListOf<TelemetryAlert>()
    counts.forEachIndexed { i, c ->
        events += engine.onSample(threadsInput(startSeq + i, (startSeq + i) * tsStepMs, byGroupMetrics(c)))
    }
    return events
}

class ThreadsGrowingDetectorTest {
    @Test
    fun `a rising coroutine group raises THREADS_GROWING and names the group`() {
        val events = runThreadsSeries(ThreadsGrowingDetector(), (0..10).map { mapOf("coroutine" to 100.0 + 2.0 * it) }, tsStepMs = 60_000L)
        val raised = events.filter { it.state == AlertState.RAISED }
        assertEquals(1, raised.size)
        assertEquals("coroutine", (raised[0].evidence["group"] as JsonPrimitive).content)
    }

    @Test
    fun `exactly GROWTH_MIN_POINTS points on a rising group is judged`() {
        val events =
            runThreadsSeries(
                ThreadsGrowingDetector(),
                (0 until AlertThresholds.GROWTH_MIN_POINTS).map {
                    mapOf("coroutine" to 100.0 + 3.0 * it)
                },
                tsStepMs = 70_000L,
            )
        assertTrue(events.any { it.state == AlertState.RAISED })
    }

    @Test
    fun `a flat thread count is silent`() {
        val events =
            runThreadsSeries(
                ThreadsGrowingDetector(),
                (0 until 20).map { mapOf("coroutine" to (100.0 + 2 * it + if (it % 2 == 0) 30.0 else -30.0)) },
            )
        assertTrue(events.none { it.state == AlertState.RAISED })
    }

    @Test
    fun `a rising group that is below the per-hour floor is silent`() {
        val events = runThreadsSeries(ThreadsGrowingDetector(), (0 until 12).map { mapOf("coroutine" to (100.0 + it * 0.01)) })
        assertTrue(events.none { it.state == AlertState.RAISED })
    }

    @Test
    fun `a missing threads byGroup is silent (cannot read)`() {
        val engine = AlertEngine(listOf(ThreadsGrowingDetector()))
        val events = mutableListOf<TelemetryAlert>()
        repeat(30) { i ->
            events += engine.onSample(threadsInput((i + 1).toLong(), (i + 1) * 5000L, JsonObject(emptyMap())))
        }
        assertTrue(events.none { it.state == AlertState.RAISED })
    }

    @Test
    fun `raises once and clears once through the engine`() {
        val rising = (0..10).map { mapOf("coroutine" to 100.0 + 2.0 * it) }
        val flat = List(190) { mapOf("coroutine" to 120.0) }
        val events = runThreadsSeries(ThreadsGrowingDetector(), rising + flat, tsStepMs = 60_000L)
        assertEquals(1, events.count { it.state == AlertState.RAISED })
        assertEquals(1, events.count { it.state == AlertState.CLEARED })
    }

    @Test
    fun `the detector is registered in defaultDetectors`() {
        assertTrue(defaultDetectors().any { it.code == "THREADS_GROWING" })
    }

    @Test
    fun `100 threads rising over 15 minutes at 5 s raises THREADS_GROWING once`() {
        val events = runThreadsSeries(ThreadsGrowingDetector(), (0..180).map { mapOf("coroutine" to 100.0 + 100.0 * it / 180) })
        val raised = events.filter { it.state == AlertState.RAISED }
        assertEquals(1, raised.size)
        assertEquals("coroutine", (raised[0].evidence["group"] as JsonPrimitive).content)
    }

    @Test
    fun `a rise of exactly THREADS_MIN_RISE over exactly THREADS_MIN_SPAN_MS is judged bad`() {
        val points = (0..10).map { Pair(it * 60_000L, mapOf("coroutine" to 100.0 + AlertThresholds.THREADS_MIN_RISE * it / 10)) }
        assertTrue(judgeAt(ThreadsGrowingDetector(), points)?.bad == true)
    }

    @Test
    fun `a span of exactly THREADS_MIN_SPAN_MS with a rise of THREADS_MIN_RISE is judged bad`() {
        val points =
            (0..9).map { Pair(it * 60_000L, mapOf("coroutine" to 100.0 + 2.0 * it)) } +
                Pair(AlertThresholds.THREADS_MIN_SPAN_MS, mapOf("coroutine" to 120.0))
        assertTrue(judgeAt(ThreadsGrowingDetector(), points)?.bad == true)
    }

    @Test
    fun `15 threads that appear in 70 s then stay flat for 2 minutes is silent (the burst case)`() {
        val events =
            runThreadsSeries(
                ThreadsGrowingDetector(),
                (0 until 15).map { mapOf("coroutine" to 100.0 + it) } + List(24) { mapOf("coroutine" to 114.0) },
            )
        assertTrue(events.none { it.state == AlertState.RAISED })
    }

    @Test
    fun `18 threads rising over 15 minutes is silent (rise rule)`() {
        val events = runThreadsSeries(ThreadsGrowingDetector(), (0..180).map { mapOf("coroutine" to 100.0 + 18.0 * it / 180) })
        assertTrue(events.none { it.state == AlertState.RAISED })
    }

    @Test
    fun `a flat group over 15 minutes is silent`() {
        val events = runThreadsSeries(ThreadsGrowingDetector(), List(181) { mapOf("coroutine" to 100.0) })
        assertTrue(events.none { it.state == AlertState.RAISED })
    }

    @Test
    fun `20 threads rising over 100 s is silent (span rule)`() {
        val events = runThreadsSeries(ThreadsGrowingDetector(), (0..20).map { mapOf("coroutine" to 100.0 + it) })
        assertTrue(events.none { it.state == AlertState.RAISED })
    }

    @Test
    fun `a rise of THREADS_MIN_RISE minus 0_01 over THREADS_MIN_SPAN_MS is silent`() {
        val points = (0..10).map { Pair(it * 60_000L, mapOf("coroutine" to 100.0 + (AlertThresholds.THREADS_MIN_RISE - 0.01) * it / 10)) }
        assertFalse(judgeAt(ThreadsGrowingDetector(), points)?.bad == true)
    }

    @Test
    fun `a span of THREADS_MIN_SPAN_MS minus 1 ms with a rise of THREADS_MIN_RISE is silent`() {
        val points =
            (0..9).map { Pair(it * 60_000L, mapOf("coroutine" to 100.0 + 2.0 * it)) } +
                Pair(AlertThresholds.THREADS_MIN_SPAN_MS - 1, mapOf("coroutine" to 120.0))
        assertFalse(judgeAt(ThreadsGrowingDetector(), points)?.bad == true)
    }

    @Test
    fun `a slope of exactly THREADS_MIN_PER_HOUR is judged bad`() {
        val points = (0..20).map { Pair(it * 60_000L, mapOf("coroutine" to 100.0 + it)) }
        assertTrue(judgeAt(ThreadsGrowingDetector(), points)?.bad == true)
    }

    @Test
    fun `a fit with rSquared of exactly GROWTH_MIN_R2 is judged bad`() {
        val t0 = 1_700_000_000_000L
        val counts = listOf(79.99825610967154, 136.23625610967153, 83.76548778065693) + List(7) { 100.0 }
        val points =
            listOf(t0 - 900_000L to counts[0], t0 + 900_000L to counts[1]) +
                List(8) { i -> t0 to counts[2 + i] }
        assertTrue(judgeAt(ThreadsGrowingDetector(), points.map { (ts, c) -> ts to mapOf("coroutine" to c) })?.bad == true)
    }
}
