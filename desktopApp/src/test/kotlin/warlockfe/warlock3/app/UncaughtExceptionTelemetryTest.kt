package warlockfe.warlock3.app

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.io.ByteArrayOutputStream
import java.io.PrintStream
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotSame
import kotlin.test.assertTrue

class UncaughtExceptionTelemetryTest {
    private var previous: Thread.UncaughtExceptionHandler? = null

    @BeforeTest
    fun saveHandler() {
        previous = Thread.getDefaultUncaughtExceptionHandler()
    }

    @AfterTest
    fun restoreHandler() {
        Thread.setDefaultUncaughtExceptionHandler(previous)
    }

    private val body: (Throwable, String) -> JsonObject = { _, name -> buildJsonObject { put("thread", name) } }

    private class FakeSink(
        private val failRecord: Boolean = false,
        val calls: MutableList<String> = mutableListOf(),
    ) : UncaughtSink {
        val flushTimeouts = mutableListOf<Long>()
        var requested = 0
        var counted = 0

        override fun recordUncaught(body: JsonObject) {
            if (failRecord) throw RuntimeException("record failed")
            calls.add("record")
        }

        override fun requestDiagnostics(): Boolean {
            calls.add("request")
            requested++
            return true
        }

        override fun flush(timeoutMs: Long): Boolean {
            calls.add("flush")
            flushTimeouts.add(timeoutMs)
            return true
        }

        override fun countUncaught() {
            counted++
        }
    }

    private class FakePrevious(
        private val calls: MutableList<String>,
    ) : Thread.UncaughtExceptionHandler {
        var count = 0

        override fun uncaughtException(
            thread: Thread,
            error: Throwable,
        ) {
            count++
            calls.add("previous")
        }
    }

    private fun invoke(thread: Thread = Thread.currentThread()) {
        Thread.getDefaultUncaughtExceptionHandler()!!.uncaughtException(thread, IllegalStateException("boom"))
    }

    @Test
    fun `start installs the telemetry handler and stop puts the previous one back`() {
        val telemetry = UncaughtExceptionTelemetry(FakeSink(), body)
        telemetry.start()
        assertNotSame(previous, Thread.getDefaultUncaughtExceptionHandler())
        telemetry.stop()
        assertEquals(previous, Thread.getDefaultUncaughtExceptionHandler())
    }

    @Test
    fun `a second start keeps the first previous handler`() {
        val previousHandler = FakePrevious(mutableListOf())
        Thread.setDefaultUncaughtExceptionHandler(previousHandler)
        val telemetry = UncaughtExceptionTelemetry(FakeSink(), body)
        telemetry.start()
        telemetry.start()
        telemetry.stop()
        assertEquals(previousHandler, Thread.getDefaultUncaughtExceptionHandler())
    }

    @Test
    fun `stop leaves a handler that was installed after start`() {
        val telemetry = UncaughtExceptionTelemetry(FakeSink(), body)
        telemetry.start()
        val other = FakePrevious(mutableListOf())
        Thread.setDefaultUncaughtExceptionHandler(other)
        telemetry.stop()
        assertEquals(other, Thread.getDefaultUncaughtExceptionHandler())
    }

    @Test
    fun `an uncaught exception records one event, requests one diagnostics bundle and flushes with 1000 ms`() {
        val sink = FakeSink()
        val telemetry = UncaughtExceptionTelemetry(sink, body)
        telemetry.start()
        invoke()
        telemetry.stop()
        assertEquals(1, sink.calls.count { it == "record" })
        assertEquals(1, sink.requested)
        assertEquals(listOf(1000L), sink.flushTimeouts)
    }

    @Test
    fun `the previous handler is called exactly once after recording`() {
        val previousHandler = FakePrevious(mutableListOf())
        Thread.setDefaultUncaughtExceptionHandler(previousHandler)
        val telemetry = UncaughtExceptionTelemetry(FakeSink(), body)
        telemetry.start()
        invoke()
        telemetry.stop()
        assertEquals(1, previousHandler.count)
    }

    @Test
    fun `the previous handler is called once even when recording throws`() {
        val previousHandler = FakePrevious(mutableListOf())
        Thread.setDefaultUncaughtExceptionHandler(previousHandler)
        val telemetry = UncaughtExceptionTelemetry(FakeSink(failRecord = true), body)
        telemetry.start()
        invoke() // must not throw
        telemetry.stop()
        assertEquals(1, previousHandler.count)
    }

    @Test
    fun `the previous handler runs after the flush`() {
        val calls = mutableListOf<String>()
        val sink = FakeSink(calls = calls)
        val previousHandler = FakePrevious(calls)
        Thread.setDefaultUncaughtExceptionHandler(previousHandler)
        val telemetry = UncaughtExceptionTelemetry(sink, body)
        telemetry.start()
        invoke()
        telemetry.stop()
        assertEquals(listOf("record", "request", "flush", "previous"), calls)
    }

    @Test
    fun `a second exception records no diagnostics request`() {
        val sink = FakeSink()
        val telemetry = UncaughtExceptionTelemetry(sink, body)
        telemetry.start()
        invoke()
        invoke()
        telemetry.stop()
        assertEquals(1, sink.requested)
    }

    @Test
    fun `the third exception is recorded and the fourth only counts`() {
        val sink = FakeSink()
        val telemetry = UncaughtExceptionTelemetry(sink, body)
        telemetry.start()
        invoke()
        invoke()
        invoke()
        assertEquals(3, sink.calls.count { it == "record" })
        assertEquals(0, sink.counted)
        invoke()
        assertEquals(3, sink.calls.count { it == "record" })
        assertEquals(1, sink.counted)
        invoke()
        assertEquals(2, sink.counted)
        telemetry.stop()
    }

    @Test
    fun `with no previous handler the exception is printed to standard error`() {
        Thread.setDefaultUncaughtExceptionHandler(null)
        val telemetry = UncaughtExceptionTelemetry(FakeSink(), body)
        telemetry.start()
        val originalErr = System.err
        val captured = ByteArrayOutputStream()
        System.setErr(PrintStream(captured))
        try {
            invoke()
        } finally {
            System.setErr(originalErr)
            telemetry.stop()
        }
        assertTrue(captured.toString().contains("Exception in thread"))
    }

    @Test
    fun `a stop followed by a start installs the handler again`() {
        val sink = FakeSink()
        val telemetry = UncaughtExceptionTelemetry(sink, body)
        telemetry.start()
        telemetry.stop()
        telemetry.start()
        assertNotSame(previous, Thread.getDefaultUncaughtExceptionHandler())
        invoke()
        assertEquals(1, sink.calls.count { it == "record" })
        telemetry.stop()
    }
}
