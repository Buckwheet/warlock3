package warlockfe.warlock3.compose.ui.window

import kotlin.concurrent.Volatile
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * Lightweight instrumentation for diagnosing multi-window / multi-connection lag. Disabled by
 * default; flip [enabled] to true to turn it on.
 *
 * When enabled, [StreamWorkQueue] records, per connection, how long each op waited in the queue
 * before running (queue backlog), how long it took to run (render cost), the peak queue depth, and a
 * per-op-type breakdown. A summary line is logged every [reportInterval], and any op that waited
 * longer than [stallThreshold] is logged immediately with a wall-clock timestamp (so a stall can be
 * lined up against a GC/safepoint pause in the JVM log). All of this is under the "StreamWorkQueue"
 * log tag.
 */
object StreamProfiling {
    @Volatile
    private var enabledValue: Boolean = false

    // Identifies the current run. Work admitted under one run revalidates this after any delay (a
    // logging call, a wait for a lock) before publishing, so a Stop -- or a Stop and restart -- cannot
    // leak its events into the run that replaced it.
    @Volatile
    internal var activation: Long = 0
        private set

    // Written from the desktop UI thread (Help -> Performance) and read from every connection's
    // consumer coroutine on Dispatchers.Default; @Volatile publishes the switch and callbacks.
    var enabled: Boolean
        get() = enabledValue
        set(value) {
            if (value == enabledValue) return
            activation++
            enabledValue = value
        }

    // Optional consumers of the summaries and stalls the queue already produces, so the desktop
    // performance monitor can surface them without the queue knowing about the UI.
    @Volatile
    var onReport: ((StreamProfileSnapshot) -> Unit)? = null

    @Volatile
    var onStall: ((StreamStallEvent) -> Unit)? = null

    val reportInterval = 5.seconds

    // An op whose queue-wait exceeds this is logged immediately with a wall-clock timestamp, so the
    // stall can be lined up against a GC/safepoint pause in the JVM log. ~15ms is roughly one dropped
    // frame, well above normal sub-millisecond waits.
    val stallThreshold = 15.milliseconds
}

/** One summarized [StreamProfiling.reportInterval] window from a [StreamWorkQueue], in milliseconds. */
data class StreamProfileSnapshot(
    val tag: String,
    val ops: Int,
    val windowMs: Long,
    val avgWaitMs: Double,
    val maxWaitMs: Double,
    val avgExecMs: Double,
    val maxExecMs: Double,
    val peakDepth: Int,
    val topOps: String,
)

/** An op that sat in its queue longer than [StreamProfiling.stallThreshold] before running. */
data class StreamStallEvent(
    val tag: String,
    val label: String,
    val waitedMs: Double,
    val queueDepth: Int,
    val timestamp: String,
)
