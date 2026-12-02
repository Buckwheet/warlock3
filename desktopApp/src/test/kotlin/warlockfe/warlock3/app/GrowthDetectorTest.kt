package warlockfe.warlock3.app

import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlin.test.fail

private fun metricsWithValue(value: Double): JsonObject = buildJsonObject { put("heap.postGcLiveMb", value) }

private fun metricsWithOffHeap(value: Double?): JsonObject =
    buildJsonObject {
        if (value == null) put("process.offHeapGapMb", JsonNull) else put("process.offHeapGapMb", value)
    }

private fun offHeapInput(
    seq: Long,
    ts: Long,
    value: Double?,
) = testDetectorInput(
    seq = seq,
    ts = ts,
    intervalMs = 5000,
    metrics = metricsWithOffHeap(value),
)

private fun runOffHeapSeries(
    detector: Detector,
    values: List<Double?>,
    startSeq: Long = 1,
    tsStepMs: Long = 5000,
): List<TelemetryAlert> {
    val engine = AlertEngine(listOf(detector))
    val events = mutableListOf<TelemetryAlert>()
    values.forEachIndexed { i, v ->
        events += engine.onSample(offHeapInput(startSeq + i, (startSeq + i) * tsStepMs, v))
    }
    return events
}

private fun input(
    seq: Long,
    ts: Long,
    value: Double,
) = testDetectorInput(
    seq = seq,
    ts = ts,
    intervalMs = 5000,
    metrics = metricsWithValue(value),
)

private fun runSeries(
    detector: Detector,
    values: List<Double>,
    startSeq: Long = 1,
    tsStepMs: Long = 5000,
): List<TelemetryAlert> {
    val engine = AlertEngine(listOf(detector))
    val events = mutableListOf<TelemetryAlert>()
    values.forEachIndexed { i, v ->
        events += engine.onSample(input(startSeq + i, (startSeq + i) * tsStepMs, v))
    }
    return events
}

private fun metricsWithHandles(value: Double?): JsonObject =
    buildJsonObject {
        if (value == null) put("process.openHandles", JsonNull) else put("process.openHandles", value)
    }

private fun handlesInput(
    seq: Long,
    ts: Long,
    value: Double?,
) = testDetectorInput(
    seq = seq,
    ts = ts,
    intervalMs = 5000,
    metrics = metricsWithHandles(value),
)

private fun runHandlesSeries(
    detector: Detector,
    values: List<Double?>,
    startSeq: Long = 1,
    tsStepMs: Long = 5000,
): List<TelemetryAlert> {
    val engine = AlertEngine(listOf(detector))
    val events = mutableListOf<TelemetryAlert>()
    values.forEachIndexed { i, v ->
        events += engine.onSample(handlesInput(startSeq + i, (startSeq + i) * tsStepMs, v))
    }
    return events
}

private fun judgeAt(
    detector: Detector,
    points: List<Pair<Long, Double>>,
): Verdict? {
    var verdict: Verdict? = null
    points.forEachIndexed { i, (ts, v) -> verdict = detector.judge(input(i + 1L, ts, v)) }
    return verdict
}

class GrowthDetectorTest {
    @Test
    fun `a rising post-GC live set raises LEAK_SUSPECT with slope, R-squared, window, first and last`() {
        val detector = leakSuspectDetector()
        val events = runSeries(detector, (0..15).map { 100.0 + 2.0 * it }, tsStepMs = 60_000L)
        val raised = events.filter { it.state == AlertState.RAISED }
        assertEquals(1, raised.size)
        val e = raised[0].evidence
        for (key in listOf("unit", "slopePerHour", "rSquared", "window", "first", "last")) {
            assertTrue(e.containsKey(key), "evidence missing $key")
        }
        assertEquals("mb", (e["unit"] as JsonPrimitive).content)
    }

    @Test
    fun `a repeated final value does not grow the window`() {
        val detector = leakSuspectDetector()
        var verdict: Verdict? = null
        for (i in 0 until AlertThresholds.GROWTH_MIN_POINTS) verdict = detector.judge(input((i + 1).toLong(), (i + 1) * 5000L, 100.0 + i))
        for (i in 0 until 3) verdict = detector.judge(input((i + 11).toLong(), (i + 11) * 5000L, 109.0))
        assertNotNull(verdict)
        assertEquals(AlertThresholds.GROWTH_MIN_POINTS.toDouble(), (verdict!!.evidence["window"] as JsonPrimitive).content.toDouble())
    }

    @Test
    fun `exactly GROWTH_MIN_POINTS points on a rising series is judged`() {
        val detector = leakSuspectDetector()
        var verdict: Verdict? = null
        repeat(AlertThresholds.GROWTH_MIN_POINTS) { i -> verdict = detector.judge(input((i + 1).toLong(), i * 70_000L, 100.0 + 3.0 * i)) }
        assertNotNull(verdict)
        assertTrue(verdict!!.bad)
    }

    @Test
    fun `a flat post-GC live set is silent`() {
        val events = runSeries(leakSuspectDetector(), List(30) { 100.0 })
        assertTrue(events.none { it.state == AlertState.RAISED })
    }

    @Test
    fun `a noisy post-GC live set with no trend is silent`() {
        val values = (0 until 20).map { if (it % 2 == 0) 100.0 else 150.0 }
        val events = runSeries(leakSuspectDetector(), values)
        assertTrue(events.none { it.state == AlertState.RAISED })
    }

    @Test
    fun `a slow rise below the MB-per-hour floor is silent`() {
        val values = (0 until 12).map { 100.0 + it * 0.01 }
        val events = runSeries(leakSuspectDetector(), values)
        assertTrue(events.none { it.state == AlertState.RAISED })
    }

    @Test
    fun `fewer than GROWTH_MIN_POINTS points are silent`() {
        val events = runSeries(leakSuspectDetector(), (0 until 5).map { 100.0 + it })
        assertTrue(events.none { it.state == AlertState.RAISED })
    }

    @Test
    fun `raises once and clears once through the engine`() {
        val detector =
            GrowthDetector(
                code = "GROWTH",
                suggestion = "check growth",
                unit = "mb",
                minPerHour = AlertThresholds.LEAK_MIN_MB_PER_HOUR,
                onlyOnChange = false,
            ) { input -> input.metrics.number("heap.postGcLiveMb") }
        val rising = (0 until 12).map { 100.0 + it }
        val flat = List(20) { 112.0 }
        val events = runSeries(detector, rising + flat)
        assertEquals(1, events.count { it.state == AlertState.RAISED })
        assertEquals(1, events.count { it.state == AlertState.CLEARED })
    }

    @Test
    fun `a rising off-heap gap raises OFFHEAP_GROWTH`() {
        val detector = offHeapGrowthDetector()
        val events = runOffHeapSeries(detector, (100..112).toList().map { it.toDouble() })
        val raised = events.filter { it.state == AlertState.RAISED }
        assertTrue(raised.isNotEmpty(), "expected OFFHEAP_GROWTH to raise")
        assertTrue(raised.any { it.code == "OFFHEAP_GROWTH" })
        val e = raised.first { it.code == "OFFHEAP_GROWTH" }.evidence
        assertEquals("mb", (e["unit"] as JsonPrimitive).content)
    }

    @Test
    fun `an unreadable off-heap gap (null) is silent`() {
        val events = runOffHeapSeries(offHeapGrowthDetector(), List(30) { null })
        assertTrue(events.none { it.state == AlertState.RAISED })
    }

    @Test
    fun `a flat off-heap gap is silent`() {
        val events = runOffHeapSeries(offHeapGrowthDetector(), List(30) { 100.0 })
        assertTrue(events.none { it.state == AlertState.RAISED })
    }

    @Test
    fun `the off-heap detector is registered in defaultDetectors`() {
        val codes = defaultDetectors().map { it.code }
        assertTrue(codes.contains("OFFHEAP_GROWTH"))
    }

    @Test
    fun `the leak detector is registered in defaultDetectors`() {
        val codes = defaultDetectors().map { it.code }
        assertTrue(codes.contains("LEAK_SUSPECT"))
    }

    @Test
    fun `a steadily rising handle count raises HANDLES_GROWING with unit count`() {
        val detector = handlesGrowingDetector()
        val events = runHandlesSeries(detector, (100..112).toList().map { it.toDouble() })
        val raised = events.filter { it.state == AlertState.RAISED }
        assertTrue(raised.isNotEmpty(), "expected HANDLES_GROWING to raise")
        assertTrue(raised.any { it.code == "HANDLES_GROWING" })
        val e = raised.first { it.code == "HANDLES_GROWING" }.evidence
        assertEquals("count", (e["unit"] as JsonPrimitive).content)
    }

    @Test
    fun `a null handle count (Windows) is silent`() {
        val events = runHandlesSeries(handlesGrowingDetector(), List(30) { null })
        assertTrue(events.none { it.state == AlertState.RAISED })
    }

    @Test
    fun `a flat handle count is silent`() {
        val events = runHandlesSeries(handlesGrowingDetector(), List(30) { 100.0 })
        assertTrue(events.none { it.state == AlertState.RAISED })
    }

    @Test
    fun `the handles detector is registered in defaultDetectors`() {
        val codes = defaultDetectors().map { it.code }
        assertTrue(codes.contains("HANDLES_GROWING"))
    }

    @Test
    fun `a steady 100 MB rise over 15 minutes at 5 s samples raises LEAK_SUSPECT once`() {
        val events = runSeries(leakSuspectDetector(), (0..180).map { 100.0 + 100.0 * it / 180 })
        assertEquals(1, events.count { it.state == AlertState.RAISED })
    }

    @Test
    fun `a rise of exactly LEAK_MIN_RISE_MB over exactly GROWTH_MIN_SPAN_MS is judged bad`() {
        val points = (0..9).map { it * 60_000L } + AlertThresholds.GROWTH_MIN_SPAN_MS
        val verdict =
            judgeAt(
                leakSuspectDetector(),
                points.mapIndexed {
                    i,
                    ts,
                    ->
                    ts to (100.0 + AlertThresholds.LEAK_MIN_RISE_MB * i / 10)
                },
            )
        assertTrue(verdict!!.bad)
    }

    @Test
    fun `a span of exactly GROWTH_MIN_SPAN_MS with a rise of LEAK_MIN_RISE_MB raises`() {
        val points = (0..9).map { it * 60_000L } + AlertThresholds.GROWTH_MIN_SPAN_MS
        val verdict = judgeAt(leakSuspectDetector(), points.mapIndexed { i, ts -> ts to (100.0 + 2.0 * i) })
        assertTrue(verdict!!.bad)
    }

    @Test
    fun `a 6 MB sawtooth over 100 s is silent`() {
        val events = runSeries(leakSuspectDetector(), (0 until 20).map { if (it % 2 == 0) 33.4 else 39.2 })
        assertTrue(events.none { it.state == AlertState.RAISED })
    }

    @Test
    fun `100 MB in 100 s is silent (span rule)`() {
        val events = runSeries(leakSuspectDetector(), (0..20).map { 100.0 + 5.0 * it })
        assertTrue(events.none { it.state == AlertState.RAISED })
    }

    @Test
    fun `a 15 MB ramp over 15 minutes is silent (rise rule)`() {
        val events = runSeries(leakSuspectDetector(), (0..180).map { 100.0 + 15.0 * it / 180 })
        assertTrue(events.none { it.state == AlertState.RAISED })
    }

    @Test
    fun `a rise of LEAK_MIN_RISE_MB minus zero point zero one over GROWTH_MIN_SPAN_MS is silent`() {
        val points = (0..9).map { it * 60_000L } + AlertThresholds.GROWTH_MIN_SPAN_MS
        val verdict =
            judgeAt(
                leakSuspectDetector(),
                points.mapIndexed { i, ts ->
                    ts to
                        (100.0 + (AlertThresholds.LEAK_MIN_RISE_MB - 0.01) * i / 10)
                },
            )
        assertFalse(verdict!!.bad)
    }

    @Test
    fun `a span of GROWTH_MIN_SPAN_MS minus one ms with a rise of LEAK_MIN_RISE_MB is silent`() {
        val points = (0..9).map { it * 60_000L } + (AlertThresholds.GROWTH_MIN_SPAN_MS - 1)
        val verdict = judgeAt(leakSuspectDetector(), points.mapIndexed { i, ts -> ts to (100.0 + 2.0 * i) })
        assertFalse(verdict!!.bad)
    }

    @Test
    fun `a flat series over 15 minutes is silent for a rise-and-span detector`() {
        val detector =
            GrowthDetector(
                code = "GROWTH",
                suggestion = "x",
                unit = "mb",
                minPerHour = AlertThresholds.LEAK_MIN_MB_PER_HOUR,
                onlyOnChange = false,
                minRise = AlertThresholds.LEAK_MIN_RISE_MB,
                minSpanMs = AlertThresholds.GROWTH_MIN_SPAN_MS,
                capacity = AlertThresholds.LEAK_WINDOW_SAMPLES,
            ) { input -> input.metrics.number("heap.postGcLiveMb") }
        val events = runSeries(detector, List(181) { 100.0 })
        assertTrue(events.none { it.state == AlertState.RAISED })
    }

    @Test
    fun `rSquared of exactly GROWTH_MIN_R2 is judged bad`() {
        val detector =
            GrowthDetector(
                code = "GROWTH",
                suggestion = "x",
                unit = "mb",
                minPerHour = 100.0,
                onlyOnChange = false,
            ) { input -> input.metrics.number("heap.postGcLiveMb") }
        val values = listOf(99.0, 99.0, 99.25, 100.0, 100.0, 100.5, 100.75, 100.5, 100.5, 100.5)
        val verdict = judgeAt(detector, values.mapIndexed { i, v -> (i * 5000L) to v })
        assertNotNull(verdict)
        assertTrue(verdict!!.bad)
    }

    @Test
    fun `perHour of exactly minPerHour is judged bad`() {
        val detector =
            GrowthDetector(
                code = "GROWTH",
                suggestion = "x",
                unit = "mb",
                minPerHour = 60.0,
                onlyOnChange = false,
            ) { input -> input.metrics.number("heap.postGcLiveMb") }
        val values = (0..9).map { 100.0 + 0.5 * it }
        val verdict = judgeAt(detector, values.mapIndexed { i, v -> (i * 30_000L) to v })
        assertNotNull(verdict)
        assertTrue(verdict!!.bad)
    }
}
