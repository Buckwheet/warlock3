package warlockfe.warlock3.app

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class DiagnosticsBundleTest {
    private val histogramText = "  1: 1234  5678 java.lang.String\n  2: 100 200 java.lang.Integer\n"

    private fun histogram(text: String?) = HistogramSource { text }

    private fun threads(list: List<DumpThread>) = ThreadDumpSource { list }

    private fun metrics(): JsonObject = buildJsonObject { put("cpu", 0.5) }

    private fun alert() = TelemetryAlert("LEAK_SUSPECT", AlertSeverity.WARN, AlertState.RAISED, buildJsonObject { put("x", 1) }, "check")

    private fun input(
        trigger: String = "manual",
        ts: Long = 1000L,
    ) = BundleInput(pid = 42, run = 7, trigger = trigger, tsEpochMs = ts, metrics = metrics(), alerts = listOf(alert()))

    private fun names(dir: File) = dir.listFiles()!!.map { it.name }.toSet()

    @Test
    fun `a bundle holds exactly the five files`() {
        val tmp = createTempDir()
        try {
            val name =
                writeDiagnosticsBundle(
                    tmp,
                    input(),
                    histogram(histogramText),
                    threads(listOf(DumpThread("t", "RUNNABLE", 1L, listOf("A.b")))),
                )
            val dir = File(tmp, name)
            assertEquals(setOf("classes.txt", "threads.json", "metrics.json", "alerts.json", "manifest.json"), names(dir))
        } finally {
            tmp.deleteRecursively()
        }
    }

    @Test
    fun `the histogram rows are written to classes file when the source reads`() {
        val tmp = createTempDir()
        try {
            val name = writeDiagnosticsBundle(tmp, input(), histogram(histogramText), threads(emptyList()))
            val content = File(File(tmp, name), "classes.txt").readText()
            assertTrue(content.contains("1234 5678 java.lang.String"))
        } finally {
            tmp.deleteRecursively()
        }
    }

    @Test
    fun `with no histogram the bundle says so and still holds threads and metrics`() {
        val tmp = createTempDir()
        try {
            val name =
                writeDiagnosticsBundle(tmp, input(), histogram(null), threads(listOf(DumpThread("t", "RUNNABLE", 1L, listOf("A.b")))))
            val dir = File(tmp, name)
            assertEquals("$HISTOGRAM_UNAVAILABLE\n", File(dir, "classes.txt").readText())
            File(dir, "threads.json").readText() // parses
            Json.parseToJsonElement(File(dir, "threads.json").readText()).jsonArray
            assertTrue(File(dir, "metrics.json").readText().contains("cpu"))
            val manifest = Json.parseToJsonElement(File(dir, "manifest.json").readText()).jsonObject
            assertEquals("unavailable", manifest["classHistogram"]!!.jsonPrimitive.content)
        } finally {
            tmp.deleteRecursively()
        }
    }

    @Test
    fun `a throwing thread source writes an empty thread list and says unavailable`() {
        val tmp = createTempDir()
        try {
            val throwing = ThreadDumpSource { throw RuntimeException("boom") }
            val name = writeDiagnosticsBundle(tmp, input(), histogram(histogramText), throwing)
            val dir = File(tmp, name)
            assertEquals("[]", File(dir, "threads.json").readText())
            val manifest = Json.parseToJsonElement(File(dir, "manifest.json").readText()).jsonObject
            assertEquals("unavailable", manifest["threads"]!!.jsonPrimitive.content)
        } finally {
            tmp.deleteRecursively()
        }
    }

    @Test
    fun `the bundle name starts with the zero-padded timestamp and the trigger`() {
        val tmp = createTempDir()
        try {
            val name =
                writeDiagnosticsBundle(tmp, input(trigger = "LEAK_SUSPECT", ts = 1000L), histogram(histogramText), threads(emptyList()))
            assertEquals("0000000001000-LEAK_SUSPECT", name)
        } finally {
            tmp.deleteRecursively()
        }
    }

    @Test
    fun `two bundles with the same timestamp and trigger both survive`() {
        val tmp = createTempDir()
        try {
            val a = writeDiagnosticsBundle(tmp, input(trigger = "LEAK_SUSPECT", ts = 1000L), histogram(histogramText), threads(emptyList()))
            val b = writeDiagnosticsBundle(tmp, input(trigger = "LEAK_SUSPECT", ts = 1000L), histogram(histogramText), threads(emptyList()))
            assertTrue(b.endsWith("-2"))
            assertTrue(File(tmp, a).exists())
            assertTrue(File(tmp, b).exists())
        } finally {
            tmp.deleteRecursively()
        }
    }

    @Test
    fun `no heap dump file is written even when the histogram is available`() {
        val tmp = createTempDir()
        try {
            val name = writeDiagnosticsBundle(tmp, input(), histogram(histogramText), threads(emptyList()))
            val dir = File(tmp, name)
            assertFalse(dir.listFiles()!!.any { it.name.endsWith(".hprof") })
            assertEquals(setOf("classes.txt", "threads.json", "metrics.json", "alerts.json", "manifest.json"), names(dir))
        } finally {
            tmp.deleteRecursively()
        }
    }

    @Test
    fun `the manifest records schema version, pid, run id, trigger and timestamp`() {
        val tmp = createTempDir()
        try {
            val name =
                writeDiagnosticsBundle(tmp, input(trigger = "LEAK_SUSPECT", ts = 1000L), histogram(histogramText), threads(emptyList()))
            val manifest = Json.parseToJsonElement(File(File(tmp, name), "manifest.json").readText()).jsonObject
            assertEquals(1, manifest["schemaVersion"]!!.jsonPrimitive.content.toInt())
            assertEquals(42, manifest["pid"]!!.jsonPrimitive.content.toLong())
            assertEquals(7, manifest["runId"]!!.jsonPrimitive.content.toLong())
            assertEquals("LEAK_SUSPECT", manifest["trigger"]!!.jsonPrimitive.content)
            assertEquals(1000L, manifest["tsEpochMs"]!!.jsonPrimitive.content.toLong())
        } finally {
            tmp.deleteRecursively()
        }
    }

    private fun createTempDir(): File =
        File(
            System.getProperty("java.io.tmpdir"),
            "diag-bundle-test-${System.currentTimeMillis()}-${kotlin.random.Random.nextInt()}",
        ).apply {
            mkdirs()
        }
}
