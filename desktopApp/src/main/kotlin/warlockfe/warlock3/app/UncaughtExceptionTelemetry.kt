package warlockfe.warlock3.app

import kotlinx.serialization.json.JsonObject
import java.util.concurrent.atomic.AtomicInteger

internal const val UNCAUGHT_EVENT_LIMIT = 3
internal const val UNCAUGHT_FLUSH_TIMEOUT_MS = 1_000L
internal const val UNCAUGHT_COUNTER = "uncaught_exceptions"
internal const val UNCAUGHT_TRIGGER = "UNCAUGHT_EXCEPTION"

/** What the handler needs from the recorder. The real adapter is slice 3's `RecorderUncaughtSink`. */
internal interface UncaughtSink {
    fun recordUncaught(body: JsonObject)

    fun requestDiagnostics(): Boolean

    fun flush(timeoutMs: Long): Boolean

    fun countUncaught()
}

/** Installed as the JVM default uncaught-exception handler while telemetry runs. Always chains to the previous one. */
internal class UncaughtExceptionTelemetry(
    private val sink: UncaughtSink,
    private val body: (Throwable, String) -> JsonObject,
) {
    private val lock = Any()
    private var installed: RecordingHandler? = null

    fun start() {
        synchronized(lock) {
            if (installed != null) return
            val handler = RecordingHandler(Thread.getDefaultUncaughtExceptionHandler())
            installed = handler
            Thread.setDefaultUncaughtExceptionHandler(handler)
        }
    }

    fun stop() {
        synchronized(lock) {
            val handler = installed ?: return
            installed = null
            // Only undo our own install: a handler set after ours is left in place.
            if (Thread.getDefaultUncaughtExceptionHandler() === handler) {
                Thread.setDefaultUncaughtExceptionHandler(handler.previous)
            }
        }
    }

    private inner class RecordingHandler(
        val previous: Thread.UncaughtExceptionHandler?,
    ) : Thread.UncaughtExceptionHandler {
        private val seen = AtomicInteger(0)

        override fun uncaughtException(
            thread: Thread,
            error: Throwable,
        ) {
            try {
                val n = seen.incrementAndGet()
                if (n <= UNCAUGHT_EVENT_LIMIT) {
                    sink.recordUncaught(body(error, thread.name))
                    if (n == 1) sink.requestDiagnostics()
                    sink.flush(UNCAUGHT_FLUSH_TIMEOUT_MS) // before chaining: the process may die right after
                } else {
                    sink.countUncaught()
                }
            } catch (_: Throwable) {
                // Recording must never stop the previous handler from running.
            } finally {
                if (previous != null) {
                    previous.uncaughtException(thread, error)
                } else {
                    System.err.print("Exception in thread \"${thread.name}\" ")
                    error.printStackTrace(System.err)
                }
            }
        }
    }
}
