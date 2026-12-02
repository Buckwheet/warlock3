package warlockfe.warlock3.app

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import java.io.File
import java.nio.file.Files
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class UncaughtExceptionWiringTest {
    private var previous: Thread.UncaughtExceptionHandler? = null
    private val seenByPrevious = mutableListOf<Boolean>()

    private val fakePrevious =
        Thread.UncaughtExceptionHandler { thread, error ->
            val lines = readLines(eventsFile())
            seenByPrevious.add(lines.any { it["kind"] == JsonPrimitive("uncaught_exception") })
        }

    private var dir: File? = null

    private fun eventsFile(): File = File(File(dir!!, "telemetry-1"), "events.jsonl")

    private fun readLines(file: File): List<JsonObject> =
        if (!file.exists()) {
            emptyList()
        } else {
            file.readLines().filter { it.isNotBlank() }.map { Json.parseToJsonElement(it) as JsonObject }
        }

    private fun uncaughtLines(): List<JsonObject> =
        readLines(eventsFile()).filter {
            (it["kind"] as? JsonPrimitive)?.content ==
                "uncaught_exception"
        }

    @BeforeTest
    fun saveDefault() {
        previous = Thread.getDefaultUncaughtExceptionHandler()
        seenByPrevious.clear()
        Thread.setDefaultUncaughtExceptionHandler(fakePrevious)
    }

    @AfterTest
    fun restoreDefault() {
        Thread.setDefaultUncaughtExceptionHandler(previous)
        dir?.deleteRecursively()
        dir = null
    }

    private fun newDir(): File {
        dir = Files.createTempDirectory("uncaught-wiring-test").toFile()
        return dir!!
    }

    private fun newSink(
        d: File,
        reg: MetricRegistry,
    ): RecorderSink {
        val recorder = TelemetryRecorder(File(d, "telemetry-1"), pid = 1, registry = reg)
        return RecorderSink(
            recorder,
            null,
            UncaughtExceptionTelemetry(RecorderUncaughtSink(recorder, reg)) { e, t ->
                uncaughtExceptionBody(e, t, null, null, null, 0L)
            },
        )
    }

    private fun invokeUncaught(threadName: String = "test-thread") {
        val thread = Thread({ throw RuntimeException("boom") }, threadName)
        thread.start()
        thread.join()
    }

    @Test
    fun `an uncaught exception during a run writes one uncaught_exception event`() {
        val d = newDir()
        val reg = MetricRegistry()
        val sink = newSink(d, reg)
        sink.runStarted(7)
        invokeUncaught()
        assertTrue(sink.flush(5000))

        val lines = uncaughtLines()
        assertEquals(1, lines.size)
        assertEquals("RuntimeException", (lines[0]["exceptionClass"] as JsonPrimitive).content.substringAfterLast('.'))
        assertTrue((lines[0]["thread"] as JsonPrimitive).content.isNotBlank())
        sink.runStopped()
    }

    @Test
    fun `the previous handler runs only after the event is on disk`() {
        val d = newDir()
        val reg = MetricRegistry()
        val sink = newSink(d, reg)
        sink.runStarted(7)
        assertTrue(uncaughtLines().isEmpty())
        invokeUncaught()
        assertTrue(sink.flush(5000))

        assertEquals(listOf(true), seenByPrevious)
        assertTrue(uncaughtLines().isNotEmpty())
        sink.runStopped()
    }

    @Test
    fun `the default handler is restored when the run stops`() {
        val d = newDir()
        val reg = MetricRegistry()
        val sink = newSink(d, reg)
        sink.runStarted(7)
        assertTrue(Thread.getDefaultUncaughtExceptionHandler() != fakePrevious)
        sink.runStopped()
        assertTrue(Thread.getDefaultUncaughtExceptionHandler() === fakePrevious)
    }

    @Test
    fun `an exception after the run stops writes no uncaught_exception event`() {
        val d = newDir()
        val reg = MetricRegistry()
        val sink = newSink(d, reg)
        sink.runStarted(7)
        sink.runStopped()
        assertTrue(sink.flush(5000))
        val before = uncaughtLines().size
        invokeUncaught()
        assertTrue(sink.flush(5000))
        assertEquals(before, uncaughtLines().size)
    }

    @Test
    fun `the fourth exception in a run writes no event and increments uncaught_exceptions`() {
        val d = newDir()
        val reg = MetricRegistry()
        val sink = newSink(d, reg)
        sink.runStarted(7)
        repeat(4) { invokeUncaught() }
        assertTrue(sink.flush(5000))

        assertEquals(3, uncaughtLines().size)
        assertEquals(1L, reg.counter("uncaught_exceptions").get())
        sink.runStopped()
    }

    @Test
    fun `a selection provider that throws still writes the event without a selection key`() {
        val d = newDir()
        val reg = MetricRegistry()
        val sink = telemetryForProcess(d, 1, reg, selectionStats = { error("boom") })
        sink.runStarted(7)
        invokeUncaught()
        assertTrue(sink.flush(5000))

        val lines = uncaughtLines()
        assertEquals(1, lines.size)
        assertNull(lines[0]["selection"])
        sink.runStopped()
    }

    @Test
    fun `a missing selection provider writes no selection key`() {
        val d = newDir()
        val reg = MetricRegistry()
        val sink = telemetryForProcess(d, 1, reg)
        sink.runStarted(7)
        invokeUncaught()
        assertTrue(sink.flush(5000))

        val lines = uncaughtLines()
        assertEquals(1, lines.size)
        assertNull(lines[0]["selection"])
        sink.runStopped()
    }
}
