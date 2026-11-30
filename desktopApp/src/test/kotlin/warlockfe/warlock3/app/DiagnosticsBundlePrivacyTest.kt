package warlockfe.warlock3.app

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.io.File
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertTrue

class DiagnosticsBundlePrivacyTest {
    private val dir: File = Files.createTempDirectory("diagnostics-privacy-test").toFile()

    private fun buildRecorder(): TelemetryRecorder {
        val registry = MetricRegistry()
        registry.jsonGauge("planted.text") { JsonPrimitive("PLANTED-SECRET-7731 in /Users/me/logs/Bob.txt") }
        return TelemetryRecorder(
            dir,
            pid = 4242,
            registry = registry,
            diagnosticsFactory = { onCaptured, onFailure ->
                DiagnosticsCapture(
                    File(dir, "diag"),
                    4242,
                    { null },
                    {
                        listOf(
                            DumpThread("java -Dtoken=PLANTED-SECRET-7731 -jar /Users/me/x.jar", "RUNNABLE", 1_000_000L, listOf("Foo.bar")),
                        )
                    },
                    onCaptured,
                    onFailure,
                )
            },
        )
    }

    private fun events(): List<JsonObject> {
        val f = File(dir, "events.jsonl")
        if (!f.exists()) return emptyList()
        return f.readLines().filter { it.isNotBlank() }.map { Json.parseToJsonElement(it) as JsonObject }
    }

    private fun awaitDiagCaptured(timeoutMs: Long = 5000): List<JsonObject> {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            val found = events().filter { (it["kind"] as? JsonPrimitive)?.content == "diag_captured" }
            if (found.isNotEmpty()) return found
            Thread.sleep(25)
        }
        return events().filter { (it["kind"] as? JsonPrimitive)?.content == "diag_captured" }
    }

    private fun diagFiles(): List<File> {
        val diag = File(dir, "diag")
        if (!diag.exists()) return emptyList()
        return diag.walkTopDown().filter { it.isFile }.toList()
    }

    private fun runAndCapture() {
        val recorder = buildRecorder()
        recorder.runStarted(7)
        recorder.recordSample(buildJsonObject { put("windows", 3) })
        assertTrue(recorder.requestManualDiagnostics())
        assertTrue(awaitDiagCaptured().isNotEmpty(), "expected a diag_captured event")
    }

    @Test
    fun `no file under diag contains the planted thread command line`() {
        try {
            runAndCapture()
            val files = diagFiles()
            assertTrue(files.isNotEmpty())
            for (f in files) {
                val text = f.readText()
                assertTrue(!text.contains("PLANTED-SECRET-7731"), "${f.name} leaked the planted secret")
                assertTrue(!text.contains("/Users/me"), "${f.name} leaked the planted path")
            }
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun `the planted metric text is filtered in metrics json`() {
        try {
            runAndCapture()
            val metrics = diagFiles().first { it.name == "metrics.json" }.readText()
            assertTrue(metrics.contains("[filtered]"))
            assertTrue(!metrics.contains("/Users/me"))
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun `the planted thread name appears in threads json only as the filtered marker`() {
        try {
            runAndCapture()
            val threads = diagFiles().first { it.name == "threads.json" }.readText()
            assertTrue(threads.contains("[filtered]"))
            assertTrue(!threads.contains("-jar"))
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun `the bundle still holds all five files after the planted input`() {
        try {
            runAndCapture()
            val names = diagFiles().map { it.name }.toSet()
            assertTrue(setOf("classes.txt", "threads.json", "metrics.json", "alerts.json", "manifest.json").all { it in names })
        } finally {
            dir.deleteRecursively()
        }
    }
}
