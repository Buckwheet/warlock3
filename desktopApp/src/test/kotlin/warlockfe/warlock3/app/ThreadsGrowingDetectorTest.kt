package warlockfe.warlock3.app

import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlin.test.Test
import kotlin.test.assertEquals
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
        val events = runThreadsSeries(ThreadsGrowingDetector(), (0..14).map { mapOf("coroutine" to (100.0 + it)) })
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
                    mapOf("coroutine" to (100.0 + it))
                },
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
        val rising = (0..14).map { mapOf("coroutine" to (100.0 + it)) }
        val flat = List(30) { mapOf("coroutine" to 100.0) }
        val events = runThreadsSeries(ThreadsGrowingDetector(), rising + flat)
        assertEquals(1, events.count { it.state == AlertState.RAISED })
        assertEquals(1, events.count { it.state == AlertState.CLEARED })
    }

    @Test
    fun `the detector is registered in defaultDetectors`() {
        assertTrue(defaultDetectors().any { it.code == "THREADS_GROWING" })
    }
}
