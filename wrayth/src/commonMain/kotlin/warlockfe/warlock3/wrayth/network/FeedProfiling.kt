package warlockfe.warlock3.wrayth.network

import kotlin.concurrent.Volatile
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * Instruments the game feed's two stages: parsing a line and dispatching the events it produced (which
 * absorbs trigger/script work and work-queue backpressure). Disabled by default; while off the read
 * loop takes no clock reads and allocates nothing per line.
 */
object FeedProfiling {
    // Written from the desktop UI thread and read from every connection's read loop.
    @Volatile
    var enabled: Boolean = false

    @Volatile
    var reportInterval: Duration = 5.seconds

    // A stage this slow is logged at once with a wall-clock timestamp, to line it up with a GC pause.
    @Volatile
    var stallThreshold: Duration = 15.milliseconds

    // Optional consumers, so the desktop performance monitor can surface what the client produces.
    @Volatile
    var onReport: ((FeedProfileSnapshot) -> Unit)? = null

    @Volatile
    var onStall: ((FeedStallEvent) -> Unit)? = null
}

data class FeedProfileSnapshot(
    val tag: String,
    val lines: Int,
    val chars: Long,
    val events: Int,
    val windowMs: Long,
    val avgParseUs: Double,
    val maxParseMs: Double,
    val avgDispatchUs: Double,
    val maxDispatchMs: Double,
)

data class FeedStallEvent(
    val tag: String,
    val stage: String,
    val durationMs: Double,
    val detail: String,
    val timestamp: String,
)

internal fun Duration.toMillisDouble(): Double = inWholeMicroseconds / 1000.0
