package warlockfe.warlock3.app

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.nio.file.Files
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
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
            assertEquals(2, events.size)
            assertEquals("session", string(events[0], "kind"))
            assertEquals("stream_stall", string(events[1], "kind"))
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

    @Test
    fun `snapshot json is rewritten after each sample`() {
        val dir = Files.createTempDirectory("telemetry-recorder-test").toFile()
        try {
            val recorder = TelemetryRecorder(dir, pid = 4242)
            recorder.runStarted(7)
            recorder.recordSample(buildJsonObject { put("windows", 3) })
            recorder.recordSample(buildJsonObject { put("windows", 4) })
            assertTrue(recorder.flush(5000))

            val snapshot = Json.parseToJsonElement(java.io.File(dir, "snapshot.json").readText()) as JsonObject
            assertTrue(snapshot.containsKey("schemaVersion"))
            assertTrue(snapshot.containsKey("pid"))
            assertTrue(snapshot.containsKey("runId"))
            assertEquals(2L, long(snapshot, "seq"))
            assertEquals(5000L, long(snapshot, "intervalMs"))
            assertTrue(snapshot["writtenAtEpochMs"] is JsonPrimitive)
            assertTrue((snapshot["writtenAtEpochMs"] as JsonPrimitive).content.toLongOrNull() != null)
            val lastSeq = snapshot["lastSeq"] as JsonObject
            assertEquals(2L, long(lastSeq, "samples"))
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun `snapshot lastSeq matches the samples file`() {
        val dir = Files.createTempDirectory("telemetry-recorder-test").toFile()
        try {
            val recorder = TelemetryRecorder(dir, pid = 4242)
            recorder.runStarted(7)
            recorder.recordSample(buildJsonObject { put("windows", 3) })
            recorder.recordSample(buildJsonObject { put("windows", 4) })
            assertTrue(recorder.flush(5000))

            val samples = readLines(java.io.File(dir, "samples.jsonl"))
            val snapshot = Json.parseToJsonElement(java.io.File(dir, "snapshot.json").readText()) as JsonObject
            val lastSeq = snapshot["lastSeq"] as JsonObject
            assertEquals(long(samples.last(), "seq"), long(lastSeq, "samples"))
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun `snapshot json carries the latest sample body`() {
        val dir = Files.createTempDirectory("telemetry-recorder-test").toFile()
        try {
            val recorder = TelemetryRecorder(dir, pid = 4242)
            recorder.runStarted(7)
            recorder.recordSample(buildJsonObject { put("windows", 3) })
            recorder.recordSample(buildJsonObject { put("windows", 42) })
            assertTrue(recorder.flush(5000))

            val snapshot = Json.parseToJsonElement(java.io.File(dir, "snapshot.json").readText()) as JsonObject
            val latest = snapshot["latestSample"] as JsonObject
            assertEquals(42L, long(latest, "windows"))
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun `no temp file is left next to snapshot json`() {
        val dir = Files.createTempDirectory("telemetry-recorder-test").toFile()
        try {
            val recorder = TelemetryRecorder(dir, pid = 4242)
            recorder.runStarted(7)
            recorder.recordSample(buildJsonObject { put("windows", 3) })
            recorder.recordEvent("stream_stall", buildJsonObject { put("ms", 1) })
            assertTrue(recorder.flush(5000))

            val names = dir.listFiles()!!.map { it.name }.toSet()
            assertEquals(setOf("samples.jsonl", "events.jsonl", "snapshot.json"), names)
        } finally {
            dir.deleteRecursively()
        }
    }

    private fun testSession() = TelemetrySession("test", false, 256, "test-os", 5000)

    @Test
    fun `the first event of a run is the session header`() {
        val dir = Files.createTempDirectory("telemetry-recorder-test").toFile()
        try {
            val recorder = TelemetryRecorder(dir, pid = 4242, session = testSession())
            recorder.runStarted(7)
            assertTrue(recorder.flush(5000))

            val events = readLines(java.io.File(dir, "events.jsonl"))
            assertEquals("session", string(events[0], "kind"))
            assertEquals("test", string(events[0], "build"))
            assertEquals(5000L, long(events[0], "intervalMs"))
            assertEquals(256L, long(events[0], "maxHeapMb"))
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun `snapshot carries session and capabilities`() {
        val dir = Files.createTempDirectory("telemetry-recorder-test").toFile()
        try {
            val recorder = TelemetryRecorder(dir, pid = 4242, session = testSession())
            recorder.runStarted(7)
            recorder.recordSample(buildJsonObject { put("windows", 3) })
            assertTrue(recorder.flush(5000))

            val snapshot = Json.parseToJsonElement(java.io.File(dir, "snapshot.json").readText()) as JsonObject
            val session = snapshot["session"] as JsonObject
            assertEquals("jvm", string(session, "jvm"))
            val capabilities = snapshot["capabilities"] as JsonObject
            assertEquals(true, (capabilities["heapMemory"] as JsonPrimitive).content.toBoolean())
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun `capabilities lists only the metrics P1 reads`() {
        val dir = Files.createTempDirectory("telemetry-recorder-test").toFile()
        try {
            val recorder = TelemetryRecorder(dir, pid = 4242, session = testSession())
            recorder.runStarted(7)
            recorder.recordSample(buildJsonObject { put("windows", 3) })
            assertTrue(recorder.flush(5000))

            val snapshot = Json.parseToJsonElement(java.io.File(dir, "snapshot.json").readText()) as JsonObject
            val capabilities = snapshot["capabilities"] as JsonObject
            assertFalse(capabilities.containsKey("cpuLoad"))
            assertFalse(capabilities.containsKey("offHeap"))
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun `a declared capability appears as true or false in snapshot capabilities`() {
        val dir = Files.createTempDirectory("telemetry-recorder-test").toFile()
        try {
            val registry = MetricRegistry()
            registry.declareCapability("processCpu", true)
            registry.declareCapability("processMemory", false)
            val recorder = TelemetryRecorder(dir, pid = 4242, session = testSession(), registry = registry)
            recorder.runStarted(7)
            recorder.recordSample(buildJsonObject { put("windows", 3) })
            assertTrue(recorder.flush(5000))

            val snapshot = Json.parseToJsonElement(java.io.File(dir, "snapshot.json").readText()) as JsonObject
            val capabilities = snapshot["capabilities"] as JsonObject
            assertEquals(true, (capabilities["processCpu"] as JsonPrimitive).content.toBoolean())
            assertEquals(false, (capabilities["processMemory"] as JsonPrimitive).content.toBoolean())
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun `declared capabilities add to the P1 flags and do not remove them`() {
        val dir = Files.createTempDirectory("telemetry-recorder-test").toFile()
        try {
            val registry = MetricRegistry()
            registry.declareCapability("processCpu", true)
            val recorder = TelemetryRecorder(dir, pid = 4242, session = testSession(), registry = registry)
            recorder.runStarted(7)
            recorder.recordSample(buildJsonObject { put("windows", 3) })
            assertTrue(recorder.flush(5000))

            val snapshot = Json.parseToJsonElement(java.io.File(dir, "snapshot.json").readText()) as JsonObject
            val capabilities = snapshot["capabilities"] as JsonObject
            assertEquals(true, (capabilities["heapMemory"] as JsonPrimitive).content.toBoolean())
            assertEquals(true, (capabilities["threadCount"] as JsonPrimitive).content.toBoolean())
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun `an undeclared capability is absent`() {
        val dir = Files.createTempDirectory("telemetry-recorder-test").toFile()
        try {
            val recorder = TelemetryRecorder(dir, pid = 4242, session = testSession())
            recorder.runStarted(7)
            recorder.recordSample(buildJsonObject { put("windows", 3) })
            assertTrue(recorder.flush(5000))

            val snapshot = Json.parseToJsonElement(java.io.File(dir, "snapshot.json").readText()) as JsonObject
            val capabilities = snapshot["capabilities"] as JsonObject
            assertFalse(capabilities.containsKey("processCpu"))
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun `every sample line carries the three telemetry counters`() {
        val dir = Files.createTempDirectory("telemetry-recorder-test").toFile()
        try {
            val recorder = TelemetryRecorder(dir, pid = 4242)
            recorder.runStarted(7)
            recorder.recordSample(buildJsonObject { put("fps", 60) })
            recorder.recordSample(buildJsonObject { put("fps", 61) })
            assertTrue(recorder.flush(5000))

            val samples = readLines(java.io.File(dir, "samples.jsonl"))
            assertEquals(2, samples.size)
            for (sample in samples) {
                assertTrue(sample.containsKey("telemetryOverheadMs"))
                assertTrue(sample.containsKey("telemetryDropped"))
                assertTrue(sample.containsKey("telemetryErrors"))
                assertTrue((sample["telemetryOverheadMs"] as JsonPrimitive).content.toDoubleOrNull() != null)
            }
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun `drops appear in the next sample`() {
        val dir = Files.createTempDirectory("telemetry-recorder-test").toFile()
        val queue = TelemetryWriterQueue(1)
        val release = CountDownLatch(1)
        val started = CountDownLatch(1)
        try {
            val recorder = TelemetryRecorder(dir, pid = 4242, queueCapacity = 1, queue = queue)
            queue.offer {
                started.countDown()
                release.await()
            }
            assertTrue(started.await(5, TimeUnit.SECONDS))
            repeat(5) { recorder.recordSample(buildJsonObject { put("fps", it) }) }
            release.countDown()
            assertTrue(recorder.flush(5000))

            val samples = readLines(java.io.File(dir, "samples.jsonl"))
            assertTrue(samples.isNotEmpty())
            assertTrue(long(samples.last(), "telemetryDropped") > 0)
        } finally {
            release.countDown()
            dir.deleteRecursively()
        }
    }

    @Test
    fun `no drops are reported when none happened`() {
        val dir = Files.createTempDirectory("telemetry-recorder-test").toFile()
        try {
            val recorder = TelemetryRecorder(dir, pid = 4242)
            recorder.runStarted(7)
            recorder.recordSample(buildJsonObject { put("fps", 60) })
            recorder.recordSample(buildJsonObject { put("fps", 61) })
            assertTrue(recorder.flush(5000))

            val samples = readLines(java.io.File(dir, "samples.jsonl"))
            assertEquals(2, samples.size)
            assertTrue(samples.all { long(it, "telemetryDropped") == 0L })
            assertTrue(samples.all { long(it, "telemetryErrors") == 0L })
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun `each sample row carries the metrics object`() {
        val dir = Files.createTempDirectory("telemetry-recorder-test").toFile()
        try {
            val registry = MetricRegistry()
            registry.gauge("x") { 3.0 }
            val recorder = TelemetryRecorder(dir, pid = 4242, registry = registry)
            recorder.runStarted(7)
            recorder.recordSample(buildJsonObject { put("fps", 60) })
            assertTrue(recorder.flush(5000))

            val samples = readLines(java.io.File(dir, "samples.jsonl"))
            assertEquals(1, samples.size)
            val metrics = samples[0]["metrics"] as JsonObject
            assertEquals(3.0, (metrics["x"] as JsonPrimitive).content.toDouble())
            assertTrue(metrics.containsKey("telemetryDroppedSeries"))
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun `snapshot json carries the same metrics object at top level`() {
        val dir = Files.createTempDirectory("telemetry-recorder-test").toFile()
        try {
            val registry = MetricRegistry()
            registry.gauge("x") { 3.0 }
            val recorder = TelemetryRecorder(dir, pid = 4242, registry = registry)
            recorder.runStarted(7)
            recorder.recordSample(buildJsonObject { put("fps", 60) })
            assertTrue(recorder.flush(5000))

            val snapshot = Json.parseToJsonElement(java.io.File(dir, "snapshot.json").readText()) as JsonObject
            val metrics = snapshot["metrics"] as JsonObject
            assertEquals(3.0, (metrics["x"] as JsonPrimitive).content.toDouble())
            assertTrue(metrics.containsKey("telemetryDroppedSeries"))
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun `metrics does not leak into events jsonl`() {
        val dir = Files.createTempDirectory("telemetry-recorder-test").toFile()
        try {
            val registry = MetricRegistry()
            registry.gauge("x") { 3.0 }
            val recorder = TelemetryRecorder(dir, pid = 4242, registry = registry)
            recorder.runStarted(7)
            recorder.recordSample(buildJsonObject { put("fps", 60) })
            recorder.recordEvent("stream_stall", buildJsonObject { put("ms", 250) })
            assertTrue(recorder.flush(5000))

            val events = readLines(java.io.File(dir, "events.jsonl"))
            assertTrue(events.isNotEmpty())
            assertTrue(events.all { !it.containsKey("metrics") })
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun `existing P1 sample fields are unchanged`() {
        val dir = Files.createTempDirectory("telemetry-recorder-test").toFile()
        try {
            val registry = MetricRegistry()
            registry.gauge("x") { 3.0 }
            val recorder = TelemetryRecorder(dir, pid = 4242, registry = registry)
            recorder.runStarted(7)
            recorder.recordSample(
                buildJsonObject {
                    put("fps", 60)
                    put("heapUsedMb", 128)
                },
            )
            assertTrue(recorder.flush(5000))

            val samples = readLines(java.io.File(dir, "samples.jsonl"))
            assertEquals(1, samples.size)
            val sample = samples[0]
            assertEquals(
                setOf(
                    "schemaVersion",
                    "pid",
                    "runId",
                    "seq",
                    "tsEpochMs",
                    "tsIso",
                    "fps",
                    "heapUsedMb",
                    "telemetryOverheadMs",
                    "telemetryDropped",
                    "telemetryErrors",
                    "metrics",
                ),
                sample.keys,
            )
            assertTrue(sample.containsKey("fps"))
            assertTrue(sample.containsKey("heapUsedMb"))
            val metrics = sample["metrics"] as JsonObject
            assertTrue(metrics.containsKey("telemetryDroppedSeries"))
        } finally {
            dir.deleteRecursively()
        }
    }

    private class FakeDetector(
        override val code: String = "fake",
    ) : Detector {
        override fun judge(input: DetectorInput): Verdict =
            Verdict(true, AlertSeverity.WARN, buildJsonObject { put("evidence", 1) }, "do something")
    }

    @Test
    fun `a raised alert is written to events jsonl as kind alert`() {
        val dir = Files.createTempDirectory("telemetry-recorder-test").toFile()
        try {
            val recorder = TelemetryRecorder(dir, pid = 4242, alertEngine = AlertEngine(listOf(FakeDetector())))
            recorder.runStarted(7)
            recorder.recordSample(buildJsonObject { put("fps", 60) })
            assertTrue(recorder.flush(5000))

            val events = readLines(java.io.File(dir, "events.jsonl"))
            val alerts = events.filter { string(it, "kind") == "alert" }
            assertEquals(1, alerts.size)
            assertEquals("fake", string(alerts[0], "code"))
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun `a detector that stays bad writes one alert event, not one per sample`() {
        val dir = Files.createTempDirectory("telemetry-recorder-test").toFile()
        try {
            val recorder = TelemetryRecorder(dir, pid = 4242, alertEngine = AlertEngine(listOf(FakeDetector())))
            recorder.runStarted(7)
            repeat(3) { recorder.recordSample(buildJsonObject { put("fps", 60) }) }
            assertTrue(recorder.flush(5000))

            val events = readLines(java.io.File(dir, "events.jsonl"))
            val alerts = events.filter { string(it, "kind") == "alert" }
            assertEquals(1, alerts.size)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun `snapshot activeAlerts lists the raised alert`() {
        val dir = Files.createTempDirectory("telemetry-recorder-test").toFile()
        try {
            val recorder = TelemetryRecorder(dir, pid = 4242, alertEngine = AlertEngine(listOf(FakeDetector())))
            recorder.runStarted(7)
            recorder.recordSample(buildJsonObject { put("fps", 60) })
            assertTrue(recorder.flush(5000))

            val snapshot = Json.parseToJsonElement(java.io.File(dir, "snapshot.json").readText()) as JsonObject
            val alerts = snapshot["activeAlerts"] as JsonArray
            assertEquals(1, alerts.size)
            assertEquals("fake", string(alerts[0] as JsonObject, "code"))
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun `snapshot activeAlerts is an empty array when no detector raised`() {
        val dir = Files.createTempDirectory("telemetry-recorder-test").toFile()
        try {
            val recorder = TelemetryRecorder(dir, pid = 4242)
            recorder.runStarted(7)
            recorder.recordSample(buildJsonObject { put("fps", 60) })
            assertTrue(recorder.flush(5000))

            val snapshot = Json.parseToJsonElement(java.io.File(dir, "snapshot.json").readText()) as JsonObject
            assertTrue(snapshot.containsKey("activeAlerts"))
            assertEquals(0, (snapshot["activeAlerts"] as JsonArray).size)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun `a new run resets the alert state and can raise again`() {
        val dir = Files.createTempDirectory("telemetry-recorder-test").toFile()
        try {
            val recorder = TelemetryRecorder(dir, pid = 4242, alertEngine = AlertEngine(listOf(FakeDetector())))
            recorder.runStarted(7)
            recorder.recordSample(buildJsonObject { put("fps", 60) })
            assertTrue(recorder.flush(5000))

            recorder.runStarted(8)
            recorder.recordSample(buildJsonObject { put("fps", 61) })
            assertTrue(recorder.flush(5000))

            val events = readLines(java.io.File(dir, "events.jsonl"))
            val alerts = events.filter { string(it, "kind") == "alert" }
            assertEquals(2, alerts.size)
            assertEquals(8L, long(alerts[1], "runId"))
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun `an alert event never leaks the sample body into events jsonl`() {
        val dir = Files.createTempDirectory("telemetry-recorder-test").toFile()
        try {
            val recorder = TelemetryRecorder(dir, pid = 4242, alertEngine = AlertEngine(listOf(FakeDetector())))
            recorder.runStarted(7)
            recorder.recordSample(buildJsonObject { put("fps", 60) })
            assertTrue(recorder.flush(5000))

            val events = readLines(java.io.File(dir, "events.jsonl"))
            val alerts = events.filter { string(it, "kind") == "alert" }
            assertTrue(alerts.isNotEmpty())
            assertTrue(alerts.all { !it.containsKey("metrics") && !it.containsKey("fps") })
        } finally {
            dir.deleteRecursively()
        }
    }
}
