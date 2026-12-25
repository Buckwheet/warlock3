package warlockfe.warlock3.compose.ui.window

import kotlin.concurrent.Volatile
import kotlin.time.TimeMark
import kotlin.time.TimeSource

/** Lightweight UI interaction latency instrumentation; disabled by default. */
object InteractionProfiling {
    @Volatile
    var enabled: Boolean = false

    @Volatile
    var onInteraction: ((InteractionSample) -> Unit)? = null

    /** Times [block] and reports it while profiling is on; otherwise just runs [block]. */
    inline fun <T> measure(
        name: String,
        itemCount: Int = 0,
        block: () -> T,
    ): T {
        if (!enabled || onInteraction == null) return block()
        val started = TimeSource.Monotonic.markNow()
        return try {
            block()
        } finally {
            onInteraction?.invoke(InteractionSample(name, started.elapsedMs(), itemCount))
        }
    }

    data class InteractionSample(
        val name: String,
        val durationMs: Double,
        val itemCount: Int = 0,
    )
}

@PublishedApi
internal fun TimeMark.elapsedMs(): Double = elapsedNow().inWholeNanoseconds / 1_000_000.0

typealias InteractionSample = InteractionProfiling.InteractionSample
