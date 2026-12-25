package warlockfe.warlock3.compose.ui.window

import kotlin.concurrent.Volatile
import kotlin.concurrent.atomics.AtomicLong
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.concurrent.atomics.incrementAndFetch
import kotlin.time.TimeSource

/** Lightweight UI interaction latency instrumentation; disabled by default. */
@OptIn(ExperimentalAtomicApi::class)
object InteractionProfiling {
    @PublishedApi internal val runId = AtomicLong(0L)

    @PublishedApi internal val epoch = TimeSource.Monotonic.markNow()

    @Volatile
    var enabled: Boolean = false
        set(value) {
            if (field == value) return
            runId.incrementAndFetch()
            field = value
        }

    @Volatile
    var onInteraction: ((InteractionSample) -> Unit)? = null

    fun begin(): Long = if (enabled && onInteraction != null) epoch.elapsedNow().inWholeNanoseconds.coerceAtLeast(0L) else -1L

    fun end(
        name: String,
        startNanos: Long,
        itemCount: Int = 0,
    ) {
        if (startNanos < 0L || !enabled) return
        val ms = (epoch.elapsedNow().inWholeNanoseconds - startNanos).coerceAtLeast(0L) / 1_000_000.0
        onInteraction?.invoke(InteractionSample(name, ms, itemCount))
    }

    /** Times [block] and reports it while profiling is on; otherwise just runs [block]. */
    inline fun <T> measure(
        name: String,
        itemCount: Int = 0,
        block: () -> T,
    ): T {
        val start = begin()
        if (start < 0L) return block()
        val callback = onInteraction ?: return block()
        val run = runId.load()
        return try {
            block()
        } finally {
            if (enabled && runId.load() == run && onInteraction === callback) end(name, start, itemCount)
        }
    }
}

data class InteractionSample(
    val name: String,
    val durationMs: Double,
    val itemCount: Int = 0,
)
