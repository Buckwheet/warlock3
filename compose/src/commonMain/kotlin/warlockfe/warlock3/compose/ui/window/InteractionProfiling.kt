package warlockfe.warlock3.compose.ui.window

import kotlin.concurrent.Volatile
import kotlin.time.TimeSource

/** Lightweight UI interaction latency instrumentation; inert until a consumer installs a callback. */
object InteractionProfiling {
    private val epoch = TimeSource.Monotonic.markNow()

    @Volatile
    var onInteraction: ((String, Double, Int) -> Unit)? = null

    fun begin(): Long = if (onInteraction != null) epoch.elapsedNow().inWholeNanoseconds else -1L

    fun end(
        name: String,
        startNanos: Long,
        itemCount: Int = 0,
    ) {
        if (startNanos < 0L) return
        onInteraction?.invoke(name, (epoch.elapsedNow().inWholeNanoseconds - startNanos) / 1_000_000.0, itemCount)
    }
}
