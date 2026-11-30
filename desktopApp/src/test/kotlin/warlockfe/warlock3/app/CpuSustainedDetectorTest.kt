package warlockfe.warlock3.app

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

private val topThreads =
    JsonArray(
        listOf(
            buildJsonObject {
                put("name", "main")
                put("cpuMs", 12.5)
            },
            buildJsonObject {
                put("name", "worker")
                put("cpuMs", 8.0)
            },
        ),
    )

private fun input(
    seq: Long,
    load: Double?,
    threads: JsonArray? = topThreads,
) = testDetectorInput(
    seq = seq,
    ts = seq * 5000,
    intervalMs = 5000,
    metrics =
        buildJsonObject {
            if (load == null) put("process.cpuLoad", JsonNull) else put("process.cpuLoad", load)
            if (threads != null) put("threads.topCpu", threads) else put("threads.topCpu", JsonNull)
        },
)

private fun runSeries(
    detector: Detector,
    loads: List<Double?>,
): List<TelemetryAlert> {
    val engine = AlertEngine(listOf(detector))
    val events = mutableListOf<TelemetryAlert>()
    loads.forEachIndexed { i, v -> events += engine.onSample(input(i + 1L, v)) }
    return events
}

class CpuSustainedDetectorTest {
    @Test
    fun `three samples above the load raise CPU_SUSTAINED with the top threads`() {
        val detector = CpuSustainedDetector()
        detector.judge(input(1, 0.90))
        detector.judge(input(2, 0.90))
        val verdict = detector.judge(input(3, 0.90))
        assertNotNull(verdict)
        assertTrue(verdict.bad)
        assertEquals(topThreads, verdict.evidence["topThreads"])
    }

    @Test
    fun `two samples above the load do not raise`() {
        val detector = CpuSustainedDetector()
        detector.judge(input(1, 0.90))
        val verdict = detector.judge(input(2, 0.90))
        assertNotNull(verdict)
        assertEquals(false, verdict.bad)
    }

    @Test
    fun `evidence contains cpuLoad`() {
        val verdict = CpuSustainedDetector().judge(input(1, 0.90))!!
        assertEquals(0.90, (verdict.evidence["cpuLoad"] as JsonPrimitive).content.toDouble())
    }

    @Test
    fun `one high sample then a low sample resets the streak`() {
        val detector = CpuSustainedDetector()
        detector.judge(input(1, 0.90))
        detector.judge(input(2, 0.50))
        detector.judge(input(3, 0.90))
        val verdict = detector.judge(input(4, 0.90))
        assertNotNull(verdict)
        assertEquals(false, verdict.bad)
    }

    @Test
    fun `an unreadable load is silent and does not reset the streak`() {
        val detector = CpuSustainedDetector()
        detector.judge(input(1, 0.90))
        detector.judge(input(2, 0.90))
        val silent = detector.judge(input(3, null))
        assertNull(silent)
        val verdict = detector.judge(input(4, 0.90))
        assertNotNull(verdict)
        assertTrue(verdict.bad)
    }

    @Test
    fun `raises once and clears once through the engine`() {
        val events = runSeries(CpuSustainedDetector(), listOf(0.90, 0.90, 0.90) + List(5) { 0.50 })
        assertEquals(1, events.count { it.state == AlertState.RAISED })
        assertEquals(1, events.count { it.state == AlertState.CLEARED })
    }

    @Test
    fun `the detector is registered in defaultDetectors`() {
        assertTrue(defaultDetectors().any { it.code == "CPU_SUSTAINED" })
    }
}
