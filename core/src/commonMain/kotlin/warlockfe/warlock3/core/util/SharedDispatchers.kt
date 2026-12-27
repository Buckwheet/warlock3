package warlockfe.warlock3.core.util

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.IO

/**
 * Bounded views of the coroutine pools shared by every session (window, tab, connection, script).
 * `Dispatchers.IO` grows to 64+ workers and `Dispatchers.Default` to the core count, and a
 * per-session dispatcher multiplies that. Sharing these views caps how many of the app's tasks run
 * at once, so every extra tab reuses the same workers.
 */
@OptIn(ExperimentalCoroutinesApi::class)
object SharedDispatchers {
    const val IO_PARALLELISM: Int = 24
    const val SCRIPT_PARALLELISM: Int = 16
    const val COMPUTE_PARALLELISM: Int = 8
    const val FEED_PARALLELISM: Int = 4

    /** App-wide IO work (network, logging, file work). */
    val io: CoroutineDispatcher = Dispatchers.IO.limitedParallelism(IO_PARALLELISM)

    /** Blocking script interpreter loops, kept apart from [io] so scripts cannot starve it. */
    val scripts: CoroutineDispatcher = Dispatchers.IO.limitedParallelism(SCRIPT_PARALLELISM)

    /** Off-UI coroutine work (flow collectors, cleanup, timers). */
    val compute: CoroutineDispatcher = Dispatchers.Default.limitedParallelism(COMPUTE_PARALLELISM)

    /** Telemetry feed publishers, kept apart from [io] so blocked sinks cannot starve socket readers. */
    val feed: CoroutineDispatcher = Dispatchers.IO.limitedParallelism(FEED_PARALLELISM)
}
