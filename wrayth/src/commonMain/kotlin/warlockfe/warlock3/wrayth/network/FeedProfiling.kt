package warlockfe.warlock3.wrayth.network

import kotlin.concurrent.Volatile
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

object FeedProfiling {
    // The switch and the run it belongs to travel as one value, so a read loop can tell the run it
    // captured from its successor; every toggle starts a new run.
    @Volatile
    private var session = false to 0L

    fun currentSession(): Pair<Boolean, Long> = session

    var enabled: Boolean
        get() = session.first
        set(value) {
            session = if (session.first == value) session else value to session.second + 1
        }

    @Volatile
    var reportInterval: Duration = 5.seconds

    @Volatile
    var stallThreshold: Duration = 15.milliseconds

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
