package warlockfe.warlock3.app

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class DiagnosticsCaptureTest {
    private fun createTempDir(): File =
        File(
            System.getProperty("java.io.tmpdir"),
            "diag-capture-test-${System.currentTimeMillis()}-${kotlin.random.Random.nextInt()}",
        ).apply { mkdirs() }

    private fun metrics(): JsonObject = buildJsonObject { put("cpu", 0.5) }

    private fun alert() = TelemetryAlert("LEAK_SUSPECT", AlertSeverity.WARN, AlertState.RAISED, buildJsonObject { put("x", 1) }, "check")

    private fun histogramText() = "  1: 1234  5678 java.lang.String\n"

    private fun waitLatch(latch: CountDownLatch) = latch.await(5, TimeUnit.SECONDS)

    @Test
    fun `a request writes a bundle and reports its name and trigger`() {
        val tmp = createTempDir()
        try {
            val latch = CountDownLatch(1)
            val seen = AtomicReference<Triple<Long, String, String>>()
            val capture =
                DiagnosticsCapture(
                    diagDir = tmp,
                    pid = 42,
                    histogram = HistogramSource { histogramText() },
                    threads = ThreadDumpSource { emptyList() },
                    onCaptured = { run, name, trigger ->
                        seen.set(Triple(run, name, trigger))
                        latch.countDown()
                    },
                    onFailure = { throw AssertionError("unexpected failure") },
                )
            assertTrue(capture.request(7, "LEAK_SUSPECT", false, metrics(), listOf(alert())))
            assertTrue(waitLatch(latch))
            val (run, name, trigger) = seen.get()
            assertEquals(7L, run)
            assertEquals("LEAK_SUSPECT", trigger)
            assertTrue(File(tmp, name).isDirectory)
        } finally {
            tmp.deleteRecursively()
        }
    }

    @Test
    fun `the manual trigger is reported as manual`() {
        val tmp = createTempDir()
        try {
            val latch = CountDownLatch(1)
            val seen = AtomicReference<String>()
            val capture =
                DiagnosticsCapture(
                    diagDir = tmp,
                    pid = 42,
                    histogram = HistogramSource { histogramText() },
                    threads = ThreadDumpSource { emptyList() },
                    onCaptured = { _, _, trigger ->
                        seen.set(trigger)
                        latch.countDown()
                    },
                    onFailure = { throw AssertionError("unexpected failure") },
                )
            assertTrue(capture.request(7, "manual", true, metrics(), emptyList()))
            assertTrue(waitLatch(latch))
            assertEquals("manual", seen.get())
        } finally {
            tmp.deleteRecursively()
        }
    }

    @Test
    fun `request returns before the capture runs`() {
        val tmp = createTempDir()
        try {
            val block = CountDownLatch(1)
            val started = CountDownLatch(1)
            val captured = AtomicBoolean(false)
            val capture =
                DiagnosticsCapture(
                    diagDir = tmp,
                    pid = 42,
                    histogram =
                        HistogramSource {
                            started.countDown()
                            block.await(5, TimeUnit.SECONDS)
                            histogramText()
                        },
                    threads = ThreadDumpSource { emptyList() },
                    onCaptured = { _, _, _ -> captured.set(true) },
                    onFailure = { throw AssertionError("unexpected failure") },
                )
            assertTrue(capture.request(7, "LEAK_SUSPECT", false, metrics(), listOf(alert())))
            assertTrue(started.await(5, TimeUnit.SECONDS))
            assertFalse(captured.get())
            block.countDown()
            // wait for capture to complete
            val deadline = System.currentTimeMillis() + 5000
            while (!captured.get() && System.currentTimeMillis() < deadline) Thread.sleep(10)
            assertTrue(captured.get())
        } finally {
            tmp.deleteRecursively()
        }
    }

    @Test
    fun `the capture never runs on the calling thread`() {
        val tmp = createTempDir()
        try {
            val seenName = AtomicReference<String>()
            val seenDaemon = AtomicReference<Boolean>()
            val latch = CountDownLatch(1)
            val capture =
                DiagnosticsCapture(
                    diagDir = tmp,
                    pid = 42,
                    histogram =
                        HistogramSource {
                            seenName.set(Thread.currentThread().name)
                            seenDaemon.set(Thread.currentThread().isDaemon)
                            histogramText()
                        },
                    threads = ThreadDumpSource { emptyList() },
                    onCaptured = { _, _, _ -> latch.countDown() },
                    onFailure = { throw AssertionError("unexpected failure") },
                )
            capture.request(7, "LEAK_SUSPECT", false, metrics(), listOf(alert()))
            assertTrue(waitLatch(latch))
            assertEquals("telemetry-diagnostics", seenName.get())
            assertNotNull(seenName.get())
            assertFalse(seenName.get() == Thread.currentThread().name)
            assertEquals(true, seenDaemon.get())
        } finally {
            tmp.deleteRecursively()
        }
    }

    @Test
    fun `a refused request writes no bundle`() {
        val tmp = createTempDir()
        try {
            var now = 1000L
            val latch = CountDownLatch(1)
            val capture =
                DiagnosticsCapture(
                    diagDir = tmp,
                    pid = 42,
                    histogram = HistogramSource { histogramText() },
                    threads = ThreadDumpSource { emptyList() },
                    onCaptured = { _, _, _ -> latch.countDown() },
                    onFailure = { throw AssertionError("unexpected failure") },
                    clock = { now },
                    limiter = DiagnosticsRateLimiter(clock = { now }, cooldownMs = 60_000, perSession = 10),
                )
            assertTrue(capture.request(7, "LEAK_SUSPECT", false, metrics(), listOf(alert())))
            assertFalse(capture.request(7, "LEAK_SUSPECT", false, metrics(), listOf(alert())))
            assertTrue(waitLatch(latch))
            // give the executor a moment; second request should not have queued anything
            Thread.sleep(100)
            assertEquals(1, tmp.listFiles { f -> f.isDirectory }!!.size)
        } finally {
            tmp.deleteRecursively()
        }
    }

    @Test
    fun `a rejected executor submission returns false and does not throw`() {
        val tmp = createTempDir()
        try {
            val executor =
                java.util.concurrent.ThreadPoolExecutor(
                    1,
                    1,
                    0L,
                    TimeUnit.MILLISECONDS,
                    java.util.concurrent.ArrayBlockingQueue(2),
                )
            executor.shutdown()
            val capture =
                DiagnosticsCapture(
                    diagDir = tmp,
                    pid = 42,
                    histogram = HistogramSource { histogramText() },
                    threads = ThreadDumpSource { emptyList() },
                    onCaptured = { _, _, _ -> },
                    onFailure = { },
                    executor = executor,
                )
            assertFalse(capture.request(7, "LEAK_SUSPECT", false, metrics(), listOf(alert())))
        } finally {
            tmp.deleteRecursively()
        }
    }

    @Test
    fun `a write failure is counted through onFailure and never thrown`() {
        val tmp = createTempDir()
        try {
            // diagDir is a regular file, so writeDiagnosticsBundle fails
            val file = File(tmp, "file.txt").apply { writeText("x") }
            val failed = AtomicBoolean(false)
            val captured = AtomicBoolean(false)
            val latch = CountDownLatch(1)
            val capture =
                DiagnosticsCapture(
                    diagDir = file,
                    pid = 42,
                    histogram = HistogramSource { histogramText() },
                    threads = ThreadDumpSource { emptyList() },
                    onCaptured = { _, _, _ -> captured.set(true) },
                    onFailure = {
                        failed.set(true)
                        latch.countDown()
                    },
                )
            assertTrue(capture.request(7, "LEAK_SUSPECT", false, metrics(), listOf(alert())))
            assertTrue(waitLatch(latch))
            assertTrue(failed.get())
            assertFalse(captured.get())
        } finally {
            tmp.deleteRecursively()
        }
    }

    @Test
    fun `the size cap runs after each capture`() {
        val tmp = createTempDir()
        try {
            val oldDir = File(tmp, "0000000000001-OLD").apply { mkdirs() }
            File(oldDir, "big.bin").writeBytes(ByteArray(1024 * 1024))
            val latch = CountDownLatch(1)
            val capture =
                DiagnosticsCapture(
                    diagDir = tmp,
                    pid = 42,
                    histogram = HistogramSource { histogramText() },
                    threads = ThreadDumpSource { emptyList() },
                    onCaptured = { _, _, _ -> latch.countDown() },
                    onFailure = { throw AssertionError("unexpected failure") },
                    maxBytes = 500 * 1024,
                )
            capture.request(7, "LEAK_SUSPECT", false, metrics(), listOf(alert()))
            assertTrue(waitLatch(latch))
            assertFalse(oldDir.exists())
            assertEquals(1, tmp.listFiles { f -> f.isDirectory }!!.size)
        } finally {
            tmp.deleteRecursively()
        }
    }

    @Test
    fun `isDiagnosticsTrigger is true for RAISED with the four codes`() {
        for (code in listOf("LEAK_SUSPECT", "OFFHEAP_GROWTH", "HEAP_NEAR_MAX", "CPU_SUSTAINED")) {
            assertTrue(isDiagnosticsTrigger(code, AlertState.RAISED))
        }
    }

    @Test
    fun `isDiagnosticsTrigger is false for CLEARED and for other codes`() {
        assertFalse(isDiagnosticsTrigger("LEAK_SUSPECT", AlertState.CLEARED))
        assertFalse(isDiagnosticsTrigger("THREADS_GROWING", AlertState.RAISED))
    }
}
