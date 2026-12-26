package warlockfe.warlock3.compose.ui.window

import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.layout.layout
import kotlin.concurrent.Volatile
import kotlin.time.TimeSource

/** One window's UI metrics since the previous flush; reported on the monitor's health cadence. */
data class WindowFrameMetrics(
    val windowName: String,
    val frameP95Ms: Double,
    val frameMaxMs: Double,
    val recomposeCount: Int,
    val lineCount: Int,
    val measuredHeightsCount: Int,
)

/** Per-window UI metrics, collected only while [collecting] is on and drained by the periodic health cadence. */
object WindowFrameTelemetry {
    private const val MAX_FRAMES = 120

    private class Metrics {
        val frames = ArrayDeque<Double>()
        var recomposeCount = 0
        var lineCount = 0
        var measuredHeightsCount = 0
    }

    private class Snapshot(
        val windowName: String,
        val frames: List<Double>,
        val recomposeCount: Int,
        val lineCount: Int,
        val measuredHeightsCount: Int,
    )

    @Volatile
    var collecting: Boolean = false
        private set
    private val lock = RenderLock()
    private val windows = mutableMapOf<String, Metrics>()

    /** Turns collection on, or off after discarding what was still unflushed. */
    fun setEnabled(value: Boolean) {
        lock.withLock {
            if (collecting != value) {
                windows.clear()
                collecting = value
            }
        }
    }

    /** Records one recomposition of [windowName]. */
    fun recordRecompose(
        windowName: String,
        lineCount: Int,
        measuredHeightsCount: Int,
    ) {
        if (!collecting) return
        lock.withLock {
            val m = windows.getOrPut(windowName) { Metrics() }
            m.recomposeCount++
            m.lineCount = lineCount
            m.measuredHeightsCount = measuredHeightsCount
        }
    }

    /** Records one rendered frame of [windowName], from composition through layout and drawing. */
    fun recordFrame(
        windowName: String,
        lineCount: Int,
        measuredHeightsCount: Int,
        frameMs: Double,
    ) {
        if (!collecting) return
        lock.withLock {
            val m = windows.getOrPut(windowName) { Metrics() }
            m.lineCount = lineCount
            m.measuredHeightsCount = measuredHeightsCount
            if (frameMs.isFinite() && frameMs >= 0.0) {
                m.frames.addLast(frameMs)
                while (m.frames.size > MAX_FRAMES) m.frames.removeFirst()
            }
        }
    }

    /** Takes the metrics collected since the last flush, leaving every window empty. */
    fun drain(): List<WindowFrameMetrics> {
        if (!collecting) return emptyList()
        val snapshot =
            lock.withLock {
                windows
                    .map { (name, m) ->
                        Snapshot(name, m.frames.toList(), m.recomposeCount, m.lineCount, m.measuredHeightsCount)
                    }.also { windows.clear() }
            }
        return snapshot.map { s ->
            val sorted = s.frames.sorted()
            val p95 = if (sorted.isEmpty()) 0.0 else sorted[((sorted.size * 95 + 99) / 100 - 1).coerceIn(0, sorted.lastIndex)]
            WindowFrameMetrics(s.windowName, p95, sorted.lastOrNull() ?: 0.0, s.recomposeCount, s.lineCount, s.measuredHeightsCount)
        }
    }
}

private val frameClockOrigin = TimeSource.Monotonic.markNow()

/**
 * Times one window's rendered frames across Compose's frame path: composition starts the frame,
 * layout or drawing starts one that invalidated no composition, and drawing ends it.
 */
internal class WindowFrameTiming(
    private val windowName: String,
    private val nowNanos: () -> Long = { frameClockOrigin.elapsedNow().inWholeNanoseconds },
) {
    @Volatile
    private var frameStartNanos: Long? = null
    private var lineCount: Int = 0
    private var measuredHeightsCount: () -> Int = { 0 }

    fun onCompositionStarted() {
        if (WindowFrameTelemetry.collecting) frameStartNanos = nowNanos()
    }

    fun onRecomposed(
        lineCount: Int,
        measuredHeightsCount: () -> Int,
    ) {
        this.lineCount = lineCount
        this.measuredHeightsCount = measuredHeightsCount
        WindowFrameTelemetry.recordRecompose(windowName, lineCount, measuredHeightsCount())
    }

    fun onLayoutStarted() {
        if (WindowFrameTelemetry.collecting && frameStartNanos == null) frameStartNanos = nowNanos()
    }

    fun onDrawStarted() {
        if (WindowFrameTelemetry.collecting && frameStartNanos == null) frameStartNanos = nowNanos()
    }

    fun onDrawFinished() {
        val started = frameStartNanos ?: return
        frameStartNanos = null
        if (!WindowFrameTelemetry.collecting) return
        val elapsedMs = (nowNanos() - started) / 1_000_000.0
        WindowFrameTelemetry.recordFrame(windowName, lineCount, measuredHeightsCount(), elapsedMs)
    }
}

internal fun Modifier.windowFrameTiming(timing: WindowFrameTiming): Modifier =
    layout { measurable, constraints ->
        timing.onLayoutStarted()
        val placeable = measurable.measure(constraints)
        layout(placeable.width, placeable.height) { placeable.place(0, 0) }
    }.drawWithContent {
        timing.onDrawStarted()
        drawContent()
        timing.onDrawFinished()
    }
