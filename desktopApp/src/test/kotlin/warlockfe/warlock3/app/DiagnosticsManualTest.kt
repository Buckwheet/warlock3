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

class DiagnosticsManualTest {
    private class ScriptedDetector(
        override val code: String,
        var bad: Boolean = true,
    ) : Detector {
        override fun judge(input: DetectorInput): Verdict = Verdict(bad, AlertSeverity.WARN, JsonObject(emptyMap()), "look")
    }

    private fun createTempDir(): File =
        File(
            System.getProperty("java.io.tmpdir"),
            "diagnostics-manual-test-${System.currentTimeMillis()}-${kotlin.random.Random.nextInt()}",
        ).apply { mkdirs() }

    private fun buildRecorder(
        dir: File,
        detector: ScriptedDetector = ScriptedDetector("LEAK_SUSPECT", bad = false),
        histogram: HistogramSource = HistogramSource { null },
        threads: ThreadDumpSource = ThreadDumpSource { emptyList() },
        registry: MetricRegistry = MetricRegistry(),
    ): TelemetryRecorder {
        val clock = { 1_000_000L }
        return TelemetryRecorder(
            dir,
            pid = 4242,
            clock = clock,
            registry = registry,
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

    private fun awaitBundleDirs(
        dir: File,
        count: Int,
        timeoutMs: Long = 5000,
    ): List<File> {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            val found = bundleDirs(dir)
            if (found.size >= count) return found
            Thread.sleep(25)
        }
        return bundleDirs(dir)
    }

    @Test
    fun `a manual capture during a run writes a bundle and announces trigger manual`() {
        val dir = createTempDir()
        try {
            val recorder = buildRecorder(dir)
            recorder.runStarted(1)
            recorder.recordSample(buildJsonObject { put("fps", 60) })
            assertTrue(recorder.flush(5000))
            assertTrue(recorder.requestManualDiagnostics())
            assertTrue(recorder.flush(5000))
            val captured = awaitDiagCaptured(dir)
            assertEquals(1, captured.size)
            assertEquals("manual", (captured[0]["trigger"] as JsonPrimitive).content)
            assertEquals(1, bundleDirs(dir).size)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun `requestManualDiagnostics is false when no run is active`() {
        val dir = createTempDir()
        try {
            val recorder = buildRecorder(dir)
            assertFalse(recorder.requestManualDiagnostics())
            assertTrue(recorder.flush(5000))
            Thread.sleep(200)
            assertTrue(bundleDirs(dir).isEmpty())
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun `after runStopped requestManualDiagnostics is false`() {
        val dir = createTempDir()
        try {
            val recorder = buildRecorder(dir)
            recorder.runStarted(1)
            recorder.runStopped()
            assertFalse(recorder.requestManualDiagnostics())
            assertTrue(recorder.flush(5000))
            Thread.sleep(200)
            assertTrue(bundleDirs(dir).isEmpty())
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun `a manual capture before any sample still writes all five bundle files`() {
        val dir = createTempDir()
        try {
            val recorder = buildRecorder(dir)
            recorder.runStarted(1)
            assertTrue(recorder.requestManualDiagnostics())
            assertTrue(recorder.flush(5000))
            val captured = awaitDiagCaptured(dir)
            assertEquals(1, captured.size)
            val bundle = bundleDirs(dir).single()
            val names = bundle.listFiles()?.map { it.name }?.toSet() ?: emptySet()
            assertEquals(setOf("classes.txt", "threads.json", "metrics.json", "alerts.json", "manifest.json"), names)
            assertTrue(File(bundle, "manifest.json").exists())
            assertEquals("{}", File(bundle, "metrics.json").readText().trim())
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun `the manual bundle carries the latest metric snapshot`() {
        val dir = createTempDir()
        try {
            val registry = MetricRegistry()
            registry.gauge("test.value") { 7.0 }
            val recorder = buildRecorder(dir, registry = registry)
            recorder.runStarted(1)
            recorder.recordSample(buildJsonObject { put("fps", 60) })
            assertTrue(recorder.flush(5000))
            assertTrue(recorder.requestManualDiagnostics())
            assertTrue(recorder.flush(5000))
            val captured = awaitDiagCaptured(dir)
            assertEquals(1, captured.size)
            val metrics = Json.parseToJsonElement(File(bundleDirs(dir).single(), "metrics.json").readText()) as JsonObject
            assertTrue(metrics.containsKey("test.value"), "metrics.json should contain test.value: $metrics")
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun `two manual captures in the same millisecond both survive`() {
        val dir = createTempDir()
        try {
            val recorder = buildRecorder(dir)
            recorder.runStarted(1)
            assertTrue(recorder.requestManualDiagnostics())
            assertTrue(recorder.requestManualDiagnostics())
            assertTrue(recorder.flush(5000))
            val found = awaitBundleDirs(dir, 2)
            assertEquals(2, found.size)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun `manual captures count toward the session cap`() {
        val dir = createTempDir()
        try {
            val recorder = buildRecorder(dir)
            recorder.runStarted(1)
            for (i in 1..12) {
                assertTrue(recorder.requestManualDiagnostics())
                assertTrue(recorder.flush(5000))
                assertEquals(i, awaitBundleDirs(dir, i).size, "capture $i should have written a bundle")
            }
            assertTrue(recorder.requestManualDiagnostics())
            assertTrue(recorder.flush(5000))
            Thread.sleep(300)
            assertEquals(12, bundleDirs(dir).size)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun `the sink default captureDiagnostics is false`() {
        assertFalse(TelemetrySink.Off.captureDiagnostics())
    }

    @Test
    fun `the manual bundle carries the latest alerts snapshot`() {
        val dir = createTempDir()
        try {
            val detector = ScriptedDetector("THREADS_GROWING", bad = true)
            val recorder = buildRecorder(dir, detector = detector)
            recorder.runStarted(1)
            recorder.recordSample(buildJsonObject { put("fps", 60) })
            assertTrue(recorder.flush(5000))
            assertTrue(recorder.requestManualDiagnostics())
            assertTrue(recorder.flush(5000))
            val captured = awaitDiagCaptured(dir)
            assertEquals(1, captured.size)
            val alerts = Json.parseToJsonElement(File(bundleDirs(dir).single(), "alerts.json").readText())
            assertTrue(alerts.toString().contains("THREADS_GROWING"), "alerts.json should contain THREADS_GROWING: $alerts")
        } finally {
            dir.deleteRecursively()
        }
    }
}
