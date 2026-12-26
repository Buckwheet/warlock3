package warlockfe.warlock3.compose.ui.window

import kotlin.concurrent.Volatile
import kotlin.concurrent.atomics.AtomicLong
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.concurrent.atomics.incrementAndFetch
import kotlin.time.TimeSource

/** Lightweight UI interaction latency instrumentation; disabled by default. */
@OptIn(ExperimentalAtomicApi::class)
object InteractionProfiling {
    const val TAB_SWITCH = "tab_switch"
    const val WINDOW_DRAG_GAP = "window_drag_gap"
    const val FIND_IN_WINDOW_MS = "find_in_window_ms"

    @PublishedApi
    internal val runId = AtomicLong(0L)

    @Volatile
    var enabled: Boolean = false
        set(value) {
            if (field == value) return
            runId.incrementAndFetch()
            field = value
        }

    @Volatile
    var onInteraction: ((InteractionSample) -> Unit)? = null

    /** Times [block] and reports it while profiling is on; otherwise just runs [block]. */
    inline fun <T> measure(
        name: String,
        itemCount: Int = 0,
        block: () -> T,
    ): T {
        if (!enabled) return block()
        val callback = onInteraction ?: return block()
        val run = runId.load()
        val started = TimeSource.Monotonic.markNow()
        return try {
            block()
        } finally {
            if (enabled && runId.load() == run && onInteraction === callback) {
                callback(InteractionSample(name, started.elapsedNow().inWholeNanoseconds / 1_000_000.0, itemCount))
            }
        }
    }

    /** Reports an already-measured duration while profiling is on. */
    fun record(
        name: String,
        durationMs: Double,
        itemCount: Int = 0,
    ) {
        if (!enabled) return
        val callback = onInteraction ?: return
        callback(InteractionSample(name, durationMs, itemCount))
    }

    /** Like [measure], but only reports when the block's result satisfies [report]. */
    inline fun <T> measure(
        name: String,
        itemCount: Int = 0,
        block: () -> T,
        report: (T) -> Boolean,
    ): T {
        if (!enabled) return block()
        val callback = onInteraction ?: return block()
        val run = runId.load()
        val started = TimeSource.Monotonic.markNow()
        var shouldReport = false
        return try {
            block().also { shouldReport = report(it) }
        } finally {
            if (shouldReport && enabled && runId.load() == run && onInteraction === callback) {
                callback(InteractionSample(name, started.elapsedNow().inWholeNanoseconds / 1_000_000.0, itemCount))
            }
        }
    }
}

data class InteractionSample(
    val name: String,
    val durationMs: Double,
    val itemCount: Int = 0,
)

private val monotonicOrigin = TimeSource.Monotonic.markNow()

/** Reports the gap between drag updates as [InteractionProfiling.WINDOW_DRAG_GAP]; a pause over [maxGapMs] re-baselines. */
class WindowDragGapTracker(
    private val nowNanos: () -> Long = { monotonicOrigin.elapsedNow().inWholeNanoseconds },
    private val maxGapMs: Double = 1_000.0,
) {
    private var lastNanos: Long? = null

    fun onDragUpdate() {
        val now = nowNanos()
        val gapMs = lastNanos?.let { (now - it) / 1_000_000.0 }
        lastNanos = now
        if (gapMs != null && gapMs in 0.0..maxGapMs) InteractionProfiling.record(InteractionProfiling.WINDOW_DRAG_GAP, gapMs)
    }

    fun reset() {
        lastNanos = null
    }
}
