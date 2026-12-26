package warlockfe.warlock3.compose.ui.window

import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.layout.layout
import kotlin.concurrent.Volatile
import kotlin.time.TimeSource

object WindowFrameTelemetry {
    private class Metrics {
        var windowName = ""
        val frames = ArrayDeque<Double>()
        var recomposes = 0
        var lines = 0
        var heights = 0
    }

    @Volatile var collecting = false
        private set
    private val lock = RenderLock()
    private val windows = mutableMapOf<Any, Metrics>()

    fun setEnabled(value: Boolean) = if (collecting == value) Unit else lock.withLock { windows.clear().also { collecting = value } }

    val record: (Any, String, Int, Int, Double?) -> Unit = { owner, name, lines, heights, ms ->
        if (collecting) {
            lock.withLock {
                val m = windows.getOrPut(owner) { Metrics().also { it.windowName = name } }
                m.lines = lines
                m.heights = heights
                if (ms == null) m.recomposes++
                if (ms != null && ms.isFinite() && ms >= 0.0) {
                    m.frames.addLast(ms)
                    if (m.frames.size > 120) m.frames.removeFirst()
                }
            }
        }
    }

    fun drain(report: (String, Double, Double, Int, Int, Int) -> Unit) {
        if (!collecting) return
        val drained = lock.withLock { windows.values.toList().also { windows.clear() } }
        drained.forEach { m ->
            val sorted = m.frames.sorted()
            val p95 = sorted.getOrElse(((sorted.size * 95 + 99) / 100 - 1).coerceAtLeast(0)) { 0.0 }
            report(m.windowName, p95, sorted.lastOrNull() ?: 0.0, m.recomposes, m.lines, m.heights)
        }
    }
}

private val frameClockOrigin = TimeSource.Monotonic.markNow()

/** One pane's in-flight frame timestamp; plain state so timing never invalidates Compose. */
internal class WindowFrameTiming {
    @Volatile var startedNanos: Long = 0L
}

internal fun startWindowFrame(s: WindowFrameTiming) {
    if (WindowFrameTelemetry.collecting && s.startedNanos == 0L) s.startedNanos = frameClockOrigin.elapsedNow().inWholeNanoseconds
}

internal fun Modifier.windowFrameTiming(
    s: WindowFrameTiming,
    n: String,
    l: Int,
    h: () -> Int,
): Modifier =
    layout { measurable, constraints ->
        startWindowFrame(s)
        val placeable = measurable.measure(constraints)
        layout(placeable.width, placeable.height) { placeable.place(0, 0) }
    }.drawWithContent {
        startWindowFrame(s)
        drawContent()
        val began = s.startedNanos
        s.startedNanos = 0L
        if (began != 0L && WindowFrameTelemetry.collecting) {
            val ms = (frameClockOrigin.elapsedNow().inWholeNanoseconds - began) / 1_000_000.0
            WindowFrameTelemetry.record(s, n, l, h(), ms)
        }
    }
