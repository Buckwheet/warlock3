package warlockfe.warlock3.compose.ui.window

import kotlin.concurrent.Volatile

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

    @Volatile
    var collecting: Boolean = false
        private set
    private val lock = Any()
    private val windows = mutableMapOf<String, Metrics>()

    /** Turns collection on, or off after discarding what was still unflushed. */
    fun setEnabled(value: Boolean) {
        if (collecting == value) return
        synchronized(lock) {
            windows.clear()
            collecting = value
        }
    }

    /** Records one recomposition of [windowName] and how long its composition frame took. */
    fun recordRecompose(
        windowName: String,
        lineCount: Int,
        measuredHeightsCount: Int,
        frameMs: Double,
    ) {
        if (!collecting) return
        synchronized(lock) {
            val m = windows.getOrPut(windowName) { Metrics() }
            m.recomposeCount++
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
        synchronized(lock) {
            val out =
                windows.map { (name, m) ->
                    val sorted = m.frames.sorted()
                    val p95 = if (sorted.isEmpty()) 0.0 else sorted[((sorted.size * 95 + 99) / 100 - 1).coerceIn(0, sorted.lastIndex)]
                    WindowFrameMetrics(name, p95, sorted.lastOrNull() ?: 0.0, m.recomposeCount, m.lineCount, m.measuredHeightsCount)
                }
            windows.clear()
            return out
        }
    }
}
