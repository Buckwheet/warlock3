package warlockfe.warlock3.compose.ui.window

import androidx.compose.ui.input.pointer.PointerEventType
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

    val record: (String, Double, Int) -> Unit = { name, durationMs, itemCount ->
        if (enabled) onInteraction?.invoke(InteractionSample(name, durationMs, itemCount))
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

class WindowDragGapTracker {
    private var lastNanos: Long? = null
    val active: Boolean get() = lastNanos != null

    fun setActive(value: Boolean) {
        lastNanos = if (value) 0L else null
    }

    fun onPointerEvent(type: PointerEventType) {
        if (type == PointerEventType.Press || type == PointerEventType.Release) setActive(type == PointerEventType.Press)
    }

    fun onDragUpdate() {
        val previous = lastNanos ?: return
        val now = monotonicOrigin.elapsedNow().inWholeNanoseconds
        lastNanos = now
        if (previous != 0L && (now - previous) / 1_000_000.0 <= 1_000.0) {
            InteractionProfiling.record(InteractionProfiling.WINDOW_DRAG_GAP, (now - previous) / 1_000_000.0, 0)
        }
    }
}
