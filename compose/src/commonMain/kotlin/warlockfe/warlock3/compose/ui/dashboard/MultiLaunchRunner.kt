package warlockfe.warlock3.compose.ui.dashboard

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.cancel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import warlockfe.warlock3.core.sge.StoredConnection

/** Milliseconds to wait between one launch starting and the next one starting. */
internal const val MULTI_LAUNCH_GAP_MS = 200L

/** How many launches may be in flight at the same time. */
internal const val MULTI_LAUNCH_CONCURRENCY = 3

/** How one launch ended. [launch] must not return until that launch's login has finished. */
internal sealed interface LaunchOutcome {
    data object Connected : LaunchOutcome

    data class Failed(
        val reason: String,
    ) : LaunchOutcome
}

/** What a batch has done so far. The runner fills it in as it goes, so a cancelled batch still reports what launched. */
internal class MultiLaunchRecord {
    val connected = mutableListOf<StoredConnection>()
    val failed = mutableListOf<Pair<StoredConnection, String>>()
}

internal class MultiLaunchRunner(
    private val launch: suspend (StoredConnection) -> LaunchOutcome,
    private val pause: suspend (Long) -> Unit,
) {
    /**
     * Launches each of [plan]'s launches in order, staggered by [MULTI_LAUNCH_GAP_MS], with at most
     * [MULTI_LAUNCH_CONCURRENCY] in flight at once. A cancellation propagates and stops the rest.
     */
    suspend fun run(
        plan: MultiLaunchPlan,
        record: MultiLaunchRecord,
    ) {
        coroutineScope {
            val batchScope = this
            val semaphore = Semaphore(MULTI_LAUNCH_CONCURRENCY)
            val recordLock = Mutex()
            plan.launches.forEachIndexed { index, connection ->
                if (index > 0) pause(MULTI_LAUNCH_GAP_MS)
                launch {
                    semaphore.withPermit {
                        val outcome =
                            try {
                                launchOrFail(connection)
                            } catch (e: CancellationException) {
                                // A child coroutine that ends cancelled does not cancel its parent, so cancel the
                                // whole batch with the same cause: siblings stop and pending launches never start.
                                batchScope.cancel(e)
                                throw e
                            }
                        when (outcome) {
                            LaunchOutcome.Connected -> {
                                recordLock.withLock { record.connected += connection }
                            }

                            is LaunchOutcome.Failed -> {
                                recordLock.withLock { record.failed += connection to outcome.reason }
                            }
                        }
                    }
                }
            }
        }
    }

    private suspend fun launchOrFail(connection: StoredConnection): LaunchOutcome =
        try {
            launch(connection)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            LaunchOutcome.Failed("Error: ${e.message}")
        }
}

/**
 * The one summary a batch shows. Lines, in order, for those present: "Launch cancelled.", "Launched: A, B",
 * "Failed: C (reason), D (reason)", "Skipped: E (already connected), F (needs password)", and, when cancelled,
 * "Not started: G, H". Joined with newlines. With nothing at all to report, "Nothing to launch."
 */
internal fun multiLaunchSummary(
    plan: MultiLaunchPlan,
    record: MultiLaunchRecord,
    cancelled: Boolean,
): String {
    val lines = mutableListOf<String>()
    if (cancelled) lines += "Launch cancelled."
    if (record.connected.isNotEmpty()) lines += "Launched: " + record.connected.joinToString(", ") { it.name }
    if (record.failed.isNotEmpty()) lines += "Failed: " + record.failed.joinToString(", ") { (c, reason) -> "${c.name} ($reason)" }
    if (plan.skipped.isNotEmpty()) {
        lines += "Skipped: " + plan.skipped.joinToString(", ") { "${it.connection.name} (${it.reason.label()})" }
    }
    val done = record.connected.toSet() + record.failed.map { it.first }
    val notStarted = plan.launches.filter { it !in done }
    if (cancelled && notStarted.isNotEmpty()) lines += "Not started: " + notStarted.joinToString(", ") { it.name }
    return if (lines.isEmpty()) "Nothing to launch." else lines.joinToString("\n")
}

private fun MultiLaunchSkip.label(): String =
    when (this) {
        MultiLaunchSkip.ALREADY_CONNECTED -> "already connected"
        MultiLaunchSkip.NEEDS_PASSWORD -> "needs password"
    }
