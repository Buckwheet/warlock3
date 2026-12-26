package warlockfe.warlock3.compose.ui.window

import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.pointerInput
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
    var canStart: () -> Boolean = { true }
    private var lastNanos = 0L
    val active: Boolean get() = lastNanos != 0L

    fun start(active: Boolean = true) = run { lastNanos = if (active) -1_000_000_001L else 0L }

    fun onPointerEvent(type: PointerEventType) {
        if (type == PointerEventType.Press) start(canStart())
        if (type == PointerEventType.Release) start(false)
    }

    fun onDragUpdate() {
        if (!active) return
        val now = monotonicOrigin.elapsedNow().inWholeNanoseconds
        val gap = now - lastNanos
        lastNanos = now
        if (gap in 1..1_000_000_000L) InteractionProfiling.record(InteractionProfiling.WINDOW_DRAG_GAP, gap / 1_000_000.0, 0)
    }

    fun onMove() = if (!active) start().also { onDragUpdate() } else onDragUpdate()

    fun pointerModifier(): Modifier =
        Modifier.pointerInput(this) {
            try {
                awaitPointerEventScope {
                    while (true) onPointerEvent(awaitPointerEvent(PointerEventPass.Initial).type)
                }
            } finally {
                start(false)
            }
        }
}

class WindowFrameTiming(
    val name: String,
) {
    @Volatile var started = 0L

    @Volatile var lineCount = 0
    var heights: Map<Long, Int> = emptyMap()

    fun start() {
        if (WindowFrameTelemetry.collecting && started == 0L) started = monotonicOrigin.elapsedNow().inWholeNanoseconds
    }
}

internal fun Modifier.frameTiming(timing: WindowFrameTiming): Modifier =
    drawWithContent {
        val began = if (WindowFrameTelemetry.collecting) monotonicOrigin.elapsedNow().inWholeNanoseconds else 0L
        drawContent()
        if (began != 0L && WindowFrameTelemetry.collecting) {
            WindowFrameTelemetry.record(timing, (monotonicOrigin.elapsedNow().inWholeNanoseconds - began) / 1_000_000.0)
        }
    }

object WindowFrameTelemetry {
    private data class WeightedFrame(
        val ms: Double,
        val weight: Long,
    )

    private class Metrics {
        var windowName = ""
        val frames = ArrayList<WeightedFrame>()
        var totalWeight = 0L
        var maxMs = 0.0
        var recomposes = 0
        var lines = 0
        var heights = 0
    }

    @Volatile var collecting = false
        private set
    private val lock = RenderLock()
    private val windows = mutableMapOf<Any, Metrics>()

    fun setEnabled(value: Boolean) = if (collecting == value) Unit else lock.withLock { windows.clear().also { collecting = value } }

    fun record(
        timing: WindowFrameTiming,
        ms: Double?,
    ) {
        if (!collecting) return
        lock.withLock {
            val m = windows.getOrPut(timing) { Metrics().also { it.windowName = timing.name } }
            m.lines = timing.lineCount
            m.heights = timing.heights.size
            if (ms == null) m.recomposes++
            if (ms != null && ms.isFinite() && ms >= 0.0) {
                if (ms > m.maxMs) m.maxMs = ms
                if (m.frames.size == 120) {
                    val sorted = m.frames.sortedBy { it.ms }
                    m.frames.clear()
                    var i = 0
                    while (i < sorted.size) {
                        val a = sorted[i]
                        val b = sorted.getOrNull(i + 1)
                        m.frames.add(if (b != null) WeightedFrame(b.ms, a.weight + b.weight) else a)
                        i += 2
                    }
                }
                m.frames.add(WeightedFrame(ms, 1L))
                m.totalWeight++
            }
        }
    }

    fun drain(report: (String, Double, Double, Int, Int, Int) -> Unit) {
        if (!collecting) return
        val drained = lock.withLock { windows.values.toList().also { windows.clear() } }
        drained.forEach { m ->
            val sorted = m.frames.sortedBy { it.ms }
            val target = (m.totalWeight * 95L + 99L) / 100L
            var acc = 0L
            var p95 = 0.0
            for (entry in sorted) {
                acc += entry.weight
                if (acc >= target) {
                    p95 = entry.ms
                    break
                }
            }
            report(m.windowName, p95, m.maxMs, m.recomposes, m.lines, m.heights)
        }
    }
}
