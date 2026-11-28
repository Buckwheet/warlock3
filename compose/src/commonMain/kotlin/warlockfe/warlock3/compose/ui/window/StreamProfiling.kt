package warlockfe.warlock3.compose.ui.window

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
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
    // The switch and the identity of the current run travel as one immutable value, so a consumer
    // that captured its run can revalidate it after any delay (logging, a lock wait) before publishing.
    private val session = MutableStateFlow(ProfilingSession())

    fun currentSession(): ProfilingSession = session.value

    // Written from the desktop UI thread and read from every connection's consumer coroutine.
    var enabled: Boolean
        get() = session.value.enabled
        set(value) {
            session.update { if (it.enabled == value) it else ProfilingSession(value, it.runId + 1) }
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

/** The profiler switch together with the identity of the run it currently belongs to. */
data class ProfilingSession(
    val enabled: Boolean = false,
    val runId: Long = 0L,
)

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
    val runId: Long = 0L,
    val flushCount: Int = 0,
    val avgFlushMs: Double = 0.0,
    val maxFlushMs: Double = 0.0,
)

/** An op that sat in its queue longer than [StreamProfiling.stallThreshold] before running. */
data class StreamStallEvent(
    val tag: String,
    val label: String,
    val waitedMs: Double,
    val queueDepth: Int,
    val timestamp: String,
    val runId: Long = 0L,
)
