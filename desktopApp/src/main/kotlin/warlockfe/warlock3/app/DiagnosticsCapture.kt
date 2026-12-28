package warlockfe.warlock3.app

import co.touchlab.kermit.Logger
import kotlinx.serialization.json.JsonElement
import java.io.File
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.ExecutorService
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/** Alert codes that capture a bundle (issue #16 decision 9). */
internal val DIAG_TRIGGER_CODES = setOf("LEAK_SUSPECT", "OFFHEAP_GROWTH", "HEAP_NEAR_MAX", "CPU_SUSTAINED")

/** True for the transitions that capture: a RAISED event with one of the four codes. */
internal fun isDiagnosticsTrigger(
    code: String,
    state: AlertState,
): Boolean = state == AlertState.RAISED && code in DIAG_TRIGGER_CODES

internal fun newDiagnosticsExecutor(): ExecutorService =
    ThreadPoolExecutor(1, 1, 0L, TimeUnit.MILLISECONDS, ArrayBlockingQueue(2)) { r ->
        Thread(r, "telemetry-diagnostics").apply { isDaemon = true }
    }

/**
 * [request] and [resetSession] are called on the writer thread only. Captures run on [executor];
 * [request] never waits for them. [onCaptured] and [onFailure] run on the executor thread.
 */
internal class DiagnosticsCapture(
    private val diagDir: File,
    private val pid: Long,
    private val histogram: HistogramSource,
    private val threads: ThreadDumpSource,
    private val onCaptured: (run: Long, file: String, trigger: String) -> Unit,
    private val onFailure: (Throwable) -> Unit,
    private val clock: () -> Long = System::currentTimeMillis,
    private val maxBytes: Long = AlertThresholds.DIAG_DIR_MAX_BYTES,
    private val limiter: DiagnosticsRateLimiter = DiagnosticsRateLimiter(clock),
    private val executor: ExecutorService = newDiagnosticsExecutor(),
) {
    private val loggedFailure = AtomicBoolean(false)

    /** False when the limiter refuses or the executor rejects. True means the capture is queued. */
    fun request(
        run: Long,
        trigger: String,
        manual: Boolean,
        metrics: JsonElement,
        alerts: List<TelemetryAlert>,
    ): Boolean {
        if (limiter.check(trigger, manual) != DiagRefusal.NONE) return false
        val input = BundleInput(pid, run, trigger, clock(), metrics, alerts)
        return try {
            executor.execute { capture(run, input) }
            true
        } catch (ignored: RejectedExecutionException) {
            false
        }
    }

    fun resetSession() = limiter.resetSession()

    private fun capture(
        run: Long,
        input: BundleInput,
    ) {
        try {
            val name = writeDiagnosticsBundle(diagDir, input, histogram, threads)
            enforceDiagnosticsCap(diagDir, maxBytes)
            onCaptured(run, name, input.trigger)
        } catch (e: Throwable) {
            onFailure(e)
            if (loggedFailure.compareAndSet(false, true)) {
                Logger.withTag("Telemetry").w(e) { "diagnostics capture failed; further failures are only counted" }
            }
        }
    }
}
