package warlockfe.warlock3.app

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class DiagnosticsRecorderTest {
    private class ScriptedDetector(
        override val code: String,
        var bad: Boolean = true,
    ) : Detector {
        override fun judge(input: DetectorInput): Verdict = Verdict(bad, AlertSeverity.WARN, JsonObject(emptyMap()), "look")
    }

    private fun createTempDir(): File =
        File(
            System.getProperty("java.io.tmpdir"),
            "diagnostics-recorder-test-${System.currentTimeMillis()}-${kotlin.random.Random.nextInt()}",
        ).apply { mkdirs() }

    private fun buildRecorder(
        dir: File,
        detector: ScriptedDetector,
        histogram: HistogramSource = HistogramSource { null },
        threads: ThreadDumpSource = ThreadDumpSource { emptyList() },
    ): TelemetryRecorder {
        val clock = { 1_000_000L }
        return TelemetryRecorder(
            dir,
            pid = 4242,
            clock = clock,
            alertEngine = AlertEngine(listOf(detector)),
            diagnosticsFactory = { onCaptured, onFailure ->
                DiagnosticsCapture(
                    File(dir, "diag"),
                    4242,
                    histogram,
                    threads,
                    onCaptured,
                    onFailure,
                    clock = clock,
                )
            },
        )
    }

    private fun events(dir: File): List<JsonObject> {
        val f = File(dir, "events.jsonl")
        if (!f.exists()) return emptyList()
        return f.readLines().filter { it.isNotBlank() }.map { Json.parseToJsonElement(it) as JsonObject }
    }

    private fun diagCaptured(dir: File): List<JsonObject> =
        events(dir).filter { (it["kind"] as? JsonPrimitive)?.content == "diag_captured" }

    private fun bundleDirs(dir: File): List<File> {
        val diag = File(dir, "diag")
        if (!diag.exists()) return emptyList()
        return diag.listFiles()?.filter { it.isDirectory }?.toList() ?: emptyList()
    }

    private fun awaitDiagCaptured(
        dir: File,
        timeoutMs: Long = 5000,
    ): List<JsonObject> {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            val found = diagCaptured(dir)
            if (found.isNotEmpty()) return found
            Thread.sleep(25)
        }
        return diagCaptured(dir)
    }

    private fun awaitErrors(
        recorder: TelemetryRecorder,
        expected: Long,
        timeoutMs: Long = 5000,
    ): Boolean {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            if (recorder.queue.errors.get() >= expected) return true
            Thread.sleep(25)
        }
        return recorder.queue.errors.get() >= expected
    }

    @Test
    fun `a raised LEAK_SUSPECT alert writes one bundle and a diag_captured event naming it`() {
        val dir = createTempDir()
        try {
            val detector = ScriptedDetector("LEAK_SUSPECT")
            val recorder = buildRecorder(dir, detector)
            recorder.runStarted(1)
            recorder.recordSample(buildJsonObject { put("fps", 60) })
            assertTrue(recorder.flush(5000))
            val captured = awaitDiagCaptured(dir)
            assertEquals(1, captured.size)
            assertEquals(1, bundleDirs(dir).size)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun `diag_captured carries the trigger code and the bundle file name`() {
        val dir = createTempDir()
        try {
            val detector = ScriptedDetector("LEAK_SUSPECT")
            val recorder = buildRecorder(dir, detector)
            recorder.runStarted(1)
            recorder.recordSample(buildJsonObject { put("fps", 60) })
            assertTrue(recorder.flush(5000))
            val captured = awaitDiagCaptured(dir)
            assertEquals(1, captured.size)
            assertEquals("LEAK_SUSPECT", (captured[0]["trigger"] as JsonPrimitive).content)
            val file = (captured[0]["file"] as JsonPrimitive).content
            assertTrue(File(File(dir, "diag"), file).exists(), "bundle file should exist: $file")
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun `a raised THREADS_GROWING alert writes no bundle`() {
        val dir = createTempDir()
        try {
            val detector = ScriptedDetector("THREADS_GROWING")
            val recorder = buildRecorder(dir, detector)
            recorder.runStarted(1)
            recorder.recordSample(buildJsonObject { put("fps", 60) })
            assertTrue(recorder.flush(5000))
            Thread.sleep(200)
            assertTrue(bundleDirs(dir).isEmpty())
            assertTrue(diagCaptured(dir).isEmpty())
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun `a cleared LEAK_SUSPECT alert writes no bundle`() {
        val dir = createTempDir()
        try {
            val detector = ScriptedDetector("LEAK_SUSPECT", bad = true)
            val recorder = buildRecorder(dir, detector)
            recorder.runStarted(1)
            recorder.recordSample(buildJsonObject { put("fps", 60) })
            assertTrue(recorder.flush(5000))
            assertEquals(1, awaitDiagCaptured(dir).size)
            detector.bad = false
            recorder.recordSample(buildJsonObject { put("fps", 61) })
            recorder.recordSample(buildJsonObject { put("fps", 62) })
            assertTrue(recorder.flush(5000))
            Thread.sleep(200)
            assertEquals(1, bundleDirs(dir).size)
            assertEquals(1, diagCaptured(dir).size)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun `a second raise of the same code inside the cooldown writes no second bundle`() {
        val dir = createTempDir()
        try {
            val detector = ScriptedDetector("LEAK_SUSPECT", bad = true)
            val recorder = buildRecorder(dir, detector)
            recorder.runStarted(1)
            recorder.recordSample(buildJsonObject { put("fps", 60) })
            assertTrue(recorder.flush(5000))
            assertEquals(1, awaitDiagCaptured(dir).size)
            detector.bad = false
            recorder.recordSample(buildJsonObject { put("fps", 61) })
            recorder.recordSample(buildJsonObject { put("fps", 62) })
            assertTrue(recorder.flush(5000))
            detector.bad = true
            recorder.recordSample(buildJsonObject { put("fps", 63) })
            assertTrue(recorder.flush(5000))
            Thread.sleep(200)
            assertEquals(1, bundleDirs(dir).size)
            assertEquals(1, diagCaptured(dir).size)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun `after runStarted the same code can capture again`() {
        val dir = createTempDir()
        try {
            val detector = ScriptedDetector("LEAK_SUSPECT", bad = true)
            val recorder = buildRecorder(dir, detector)
            recorder.runStarted(1)
            recorder.recordSample(buildJsonObject { put("fps", 60) })
            assertTrue(recorder.flush(5000))
            assertEquals(1, awaitDiagCaptured(dir).size)
            recorder.runStarted(2)
            recorder.recordSample(buildJsonObject { put("fps", 61) })
            assertTrue(recorder.flush(5000))
            val deadline = System.currentTimeMillis() + 5000
            while (System.currentTimeMillis() < deadline && bundleDirs(dir).size < 2) Thread.sleep(25)
            assertEquals(2, bundleDirs(dir).size)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun `a failed capture counts in telemetryErrors and announces nothing`() {
        val dir = createTempDir()
        try {
            val detector = ScriptedDetector("LEAK_SUSPECT")
            val recorder = buildRecorder(dir, detector, histogram = HistogramSource { throw RuntimeException("boom") })
            recorder.runStarted(1)
            recorder.recordSample(buildJsonObject { put("fps", 60) })
            assertTrue(recorder.flush(5000))
            assertTrue(awaitErrors(recorder, 1))
            assertTrue(diagCaptured(dir).isEmpty())
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun `a raised alert is written to events jsonl`() {
        val dir = createTempDir()
        try {
            val detector = ScriptedDetector("LEAK_SUSPECT")
            val recorder = buildRecorder(dir, detector)
            recorder.runStarted(1)
            recorder.recordSample(buildJsonObject { put("fps", 60) })
            assertTrue(recorder.flush(5000))
            val alerts = events(dir).filter { (it["kind"] as? JsonPrimitive)?.content == "alert" }
            assertEquals(1, alerts.size)
            assertEquals("LEAK_SUSPECT", (alerts[0]["code"] as JsonPrimitive).content)
        } finally {
            dir.deleteRecursively()
        }
    }
}
