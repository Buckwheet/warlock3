package warlockfe.warlock3.app

import co.touchlab.kermit.Logger
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import warlockfe.warlock3.compose.ui.window.InteractionProfiling
import warlockfe.warlock3.compose.ui.window.StreamProfiling
import warlockfe.warlock3.wrayth.network.FeedProfiling
import java.io.File

/**
 * Wires the queue's profiling callbacks to [monitor] and registers their teardown, so the production
 * cleanup can be exercised from tests: disable the monitor first (invalidating its run under the
 * monitor lock) and only then disconnect the callbacks.
 */
internal fun registerPerformanceMonitor(
    monitor: PerformanceMonitor,
    cleanups: MutableList<() -> Unit>,
) {
    StreamProfiling.onReport = monitor::recordStreamReport
    StreamProfiling.onStall = monitor::recordStall
    FeedProfiling.onReport = monitor::recordFeedReport
    FeedProfiling.onStall = monitor::recordFeedStall
    InteractionProfiling.onInteraction = monitor::recordInteraction
    cleanups += {
        monitor.setEnabled(false)
        StreamProfiling.onReport = null
        StreamProfiling.onStall = null
        FeedProfiling.onReport = null
        FeedProfiling.onStall = null
        InteractionProfiling.onInteraction = null
    }
}

/**
 * Takes one sample on [ioDispatcher] and logs it, returning whether a line was published. The run is
 * rechecked on the caller's context immediately before logging: a Stop or restart that committed
 * while the IO sample was in flight — but before Compose cancels the old sampler effect — must not
 * publish a summary for the run that no longer exists.
 */
internal suspend fun sampleAndLogPerformance(
    monitor: PerformanceMonitor,
    perfLogFile: File,
    perfLogger: Logger,
    perfRun: Long,
    windows: Int,
    tabs: Int,
    connected: Int,
    ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
): Boolean {
    // Sample and append under the CSV lock so rows stay in sampling order.
    val result =
        withContext(ioDispatcher) {
            monitor.sampleAndAppend(perfLogFile, windows, tabs, connected, perfRun)
        }
    if (result == null) return false
    val current = monitor.state.value
    if (!current.enabled || current.runId != perfRun) return false
    val (sample, written) = result
    perfLogger.i { monitor.formatSummary(sample) }
    if (!written) perfLogger.e { "Could not write $perfLogFile" }
    return true
}
