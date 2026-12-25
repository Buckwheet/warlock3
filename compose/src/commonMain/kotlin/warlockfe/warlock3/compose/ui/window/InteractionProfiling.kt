package warlockfe.warlock3.compose.ui.window

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlin.concurrent.Volatile
import kotlin.time.TimeMark
import kotlin.time.TimeSource

/**
 * Lightweight UI interaction latency instrumentation; disabled by default.
 *
 * The switch and the identity of the current run travel as one immutable value, as in
 * [StreamProfiling], so a measurement that suspended can revalidate its run before reporting:
 * work that started under a stopped or replaced run is dropped instead of being charged to the run
 * that took its place.
 */
object InteractionProfiling {
    private val session = MutableStateFlow(ProfilingSession())

    fun currentSession(): ProfilingSession = session.value

    // Written from the desktop UI thread and read from the UI thread that measures interactions.
    var enabled: Boolean
        get() = session.value.enabled
        set(value) {
            session.update { if (it.enabled == value) it else ProfilingSession(value, it.runId + 1) }
        }

    @Volatile
    var onInteraction: ((InteractionSample) -> Unit)? = null

    /** Times [block] and reports it while profiling is on; otherwise just runs [block]. */
    inline fun <T> measure(
        name: String,
        itemCount: Int = 0,
        block: () -> T,
    ): T {
        val start = currentSession()
        if (!start.enabled) return block()
        val callback = onInteraction ?: return block()
        val started = TimeSource.Monotonic.markNow()
        return try {
            block()
        } finally {
            // [block] may have suspended across a Stop or a restart: only the run that started the
            // measurement may report it, and only to the callback that was installed then.
            if (currentSession() == start && onInteraction === callback) {
                callback.invoke(InteractionSample(name, started.elapsedMs(), itemCount, start.runId))
            }
        }
    }

    data class InteractionSample(
        val name: String,
        val durationMs: Double,
        val itemCount: Int = 0,
        val runId: Long = 0L,
    )
}

@PublishedApi
internal fun TimeMark.elapsedMs(): Double = elapsedNow().inWholeNanoseconds / 1_000_000.0

typealias InteractionSample = InteractionProfiling.InteractionSample
