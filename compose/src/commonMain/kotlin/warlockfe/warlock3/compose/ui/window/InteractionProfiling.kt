package warlockfe.warlock3.compose.ui.window

import kotlin.concurrent.Volatile
import kotlin.concurrent.atomics.AtomicLong
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.concurrent.atomics.incrementAndFetch
import kotlin.time.TimeMark
import kotlin.time.TimeSource

/**
 * Lightweight UI interaction latency instrumentation; disabled by default.
 *
 * The switch carries an internal run identity, bumped whenever [enabled] flips, so a measurement
 * that suspended across a Stop or a restart is dropped instead of being charged to the run that
 * took its place. That bookkeeping stays out of [InteractionSample], whose schema is just the
 * measurement itself.
 */
@OptIn(ExperimentalAtomicApi::class)
object InteractionProfiling {
    @Volatile
    var enabled: Boolean = false
        set(value) {
            if (field == value) return
            runId.incrementAndFetch()
            field = value
        }

    @Volatile
    var onInteraction: ((InteractionSample) -> Unit)? = null

    /**
     * Run-aware delivery hook for [PerformanceMonitor] so the run identity captured before the
     * block can be revalidated under the monitor lock without adding lifecycle fields to
     * [InteractionSample].
     */
    @Volatile
    var onSample: ((InteractionSample, Long) -> Unit)? = null

    private val runId = AtomicLong(0L)

    fun currentRun(): Long = runId.load()

    @PublishedApi
    internal fun isCurrent(
        run: Long,
        callback: ((InteractionSample) -> Unit)?,
        sampleCallback: ((InteractionSample, Long) -> Unit)?,
    ): Boolean = enabled && runId.load() == run && onInteraction === callback && onSample === sampleCallback

    /** Times [block] and reports it while profiling is on; otherwise just runs [block]. */
    inline fun <T> measure(
        name: String,
        itemCount: Int = 0,
        block: () -> T,
    ): T {
        if (!enabled) return block()
        val callback = onInteraction
        val sampleCallback = onSample
        if (callback == null && sampleCallback == null) return block()
        val run = currentRun()
        val started = TimeSource.Monotonic.markNow()
        return try {
            block()
        } finally {
            if (isCurrent(run, callback, sampleCallback)) {
                val sample = InteractionSample(name, started.elapsedMs(), itemCount)
                callback?.invoke(sample)
                sampleCallback?.invoke(sample, run)
            }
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
