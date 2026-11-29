package warlockfe.warlock3.app

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import warlockfe.warlock3.compose.ui.window.StreamProfiling
import warlockfe.warlock3.wrayth.network.FeedProfiling
import java.io.File
import java.nio.file.Files
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class TelemetrySinkTest {
    @AfterTest
    fun restoreProfilers() {
        StreamProfiling.enabled = false
        FeedProfiling.enabled = false
    }

    private fun readLines(file: File): List<JsonObject> =
        file.readLines().filter { it.isNotBlank() }.map { Json.parseToJsonElement(it) as JsonObject }

    @Test
    fun `a CSV-sampler row produces one samples jsonl record for the run`() {
        val dir = Files.createTempDirectory("telemetry-sink-test").toFile()
        try {
            val telemetry = telemetryForProcess(dir, 1)
            val monitor = PerformanceMonitor(telemetry = telemetry)
            monitor.setEnabled(true)
            val runId = monitor.state.value.runId
            val csvFile = File(dir, "out.csv")
            val result = monitor.sampleAndAppend(csvFile, 2, 5, 3, runId)
            assertTrue(result != null && result.second)
            assertTrue(telemetry.flush(5000))

            val lines = readLines(File(File(dir, "telemetry-1"), "samples.jsonl"))
            assertEquals(1, lines.size)
            assertEquals(2, (lines[0]["windows"] as JsonPrimitive).content.toInt())
            assertEquals(runId, (lines[0]["runId"] as JsonPrimitive).content.toLong())
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun `manual Sample now writes no telemetry record`() {
        val dir = Files.createTempDirectory("telemetry-sink-test").toFile()
        try {
            val telemetry = telemetryForProcess(dir, 1)
            val monitor = PerformanceMonitor(telemetry = telemetry)
            monitor.setEnabled(true)
            monitor.sample(1, 1, 0)
            assertTrue(telemetry.flush(5000))

            val samples = File(File(dir, "telemetry-1"), "samples.jsonl")
            assertFalse(samples.exists() && samples.readLines().any { it.isNotBlank() })
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun `profiling off creates no telemetry directory`() {
        val dir = Files.createTempDirectory("telemetry-sink-test").toFile()
        try {
            val telemetry = telemetryForProcess(dir, 1)
            val monitor = PerformanceMonitor(telemetry = telemetry)
            val result = monitor.sampleAndAppend(File(dir, "out.csv"), 2, 5, 3, monitor.state.value.runId)
            assertEquals(null, result)
            assertFalse(File(dir, "telemetry-1").exists())
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun `stopping profiling enqueues run_stopped`() {
        val dir = Files.createTempDirectory("telemetry-sink-test").toFile()
        try {
            val telemetry = telemetryForProcess(dir, 1)
            val monitor = PerformanceMonitor(telemetry = telemetry)
            monitor.setEnabled(true)
            monitor.setEnabled(false)
            assertTrue(telemetry.flush(5000))

            val events = readLines(File(File(dir, "telemetry-1"), "events.jsonl"))
            assertEquals("run_stopped", (events.last()["kind"] as JsonPrimitive).content)
        } finally {
            dir.deleteRecursively()
        }
    }
}
