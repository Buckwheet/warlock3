package warlockfe.warlock3.app

import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlin.test.Test
import kotlin.test.assertEquals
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

class GrowthDetectorTest {
    @Test
    fun `a rising post-GC live set raises LEAK_SUSPECT with slope, R-squared, window, first and last`() {
        val detector = leakSuspectDetector()
        val events = runSeries(detector, (100..112).toList().map { it.toDouble() })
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
        repeat(AlertThresholds.GROWTH_MIN_POINTS) { i -> verdict = detector.judge(input((i + 1).toLong(), (i + 1) * 5000L, 100.0 + i)) }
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
}
