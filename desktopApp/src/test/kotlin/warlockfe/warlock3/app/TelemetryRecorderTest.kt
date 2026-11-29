package warlockfe.warlock3.app

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class TelemetryRecorderTest {
    private fun readLines(file: java.io.File): List<JsonObject> =
        file.readLines().filter { it.isNotBlank() }.map { Json.parseToJsonElement(it) as JsonObject }

    private fun long(
        obj: JsonObject,
        key: String,
    ): Long = (obj[key] as JsonPrimitive).content.toLong()

    private fun string(
        obj: JsonObject,
        key: String,
    ): String = (obj[key] as JsonPrimitive).content

    @Test
    fun `samples and events are written with the run's runId`() {
        val dir = Files.createTempDirectory("telemetry-recorder-test").toFile()
        try {
            val recorder = TelemetryRecorder(dir, pid = 4242)
            recorder.runStarted(7)
            recorder.recordSample(buildJsonObject { put("fps", 60) })
            recorder.recordSample(buildJsonObject { put("fps", 61) })
            recorder.recordEvent("stream_stall", buildJsonObject { put("ms", 250) })
            assertTrue(recorder.flush(5000))

            val samples = readLines(java.io.File(dir, "samples.jsonl"))
            assertEquals(2, samples.size)
            assertEquals(1L, long(samples[0], "seq"))
            assertEquals(2L, long(samples[1], "seq"))
            assertTrue(samples.all { long(it, "runId") == 7L })

            val events = readLines(java.io.File(dir, "events.jsonl"))
            assertEquals(1, events.size)
            assertEquals("stream_stall", string(events[0], "kind"))
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun `a new run restarts seq at 1 and changes runId`() {
        val dir = Files.createTempDirectory("telemetry-recorder-test").toFile()
        try {
            val recorder = TelemetryRecorder(dir, pid = 4242)
            recorder.runStarted(7)
            recorder.recordSample(buildJsonObject { put("fps", 60) })
            recorder.recordSample(buildJsonObject { put("fps", 61) })
            recorder.recordEvent("stream_stall", buildJsonObject { put("ms", 250) })
            assertTrue(recorder.flush(5000))

            recorder.runStarted(8)
            recorder.recordSample(buildJsonObject { put("fps", 62) })
            assertTrue(recorder.flush(5000))

            val samples = readLines(java.io.File(dir, "samples.jsonl"))
            val newRunLines = samples.drop(2)
            assertEquals(1, newRunLines.size)
            assertEquals(8L, long(newRunLines[0], "runId"))
            assertEquals(1L, long(newRunLines[0], "seq"))
            assertTrue(newRunLines.all { long(it, "runId") != 7L })
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun `nothing is written before a run starts`() {
        val dir = Files.createTempDirectory("telemetry-recorder-test").toFile()
        try {
            dir.deleteRecursively()
            val recorder = TelemetryRecorder(dir, pid = 4242)
            assertTrue(recorder.flush(5000))
            assertFalse(dir.exists())
        } finally {
            dir.deleteRecursively()
        }
    }
}
