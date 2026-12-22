package warlockfe.warlock3.compose.ui.dashboard

import warlockfe.warlock3.core.sge.StoredConnection

/** Why a ticked connection is left out of a multi launch. */
internal enum class MultiLaunchSkip { ALREADY_CONNECTED, NEEDS_PASSWORD }

internal data class SkippedLaunch(
    val connection: StoredConnection,
    val reason: MultiLaunchSkip,
)

/** The connections a multi launch dials, in launch order, and the ticked ones it leaves out. */
internal data class MultiLaunchPlan(
    val launches: List<StoredConnection>,
    val skipped: List<SkippedLaunch>,
)

/**
 * Plans a multi launch. Only ids in [selectedIds] are considered, in the order of [orderedConnections]
 * (the on-screen order), never the order they were ticked. A connection whose mode is not eligible for
 * multi launch (the same predicate that shows its checkbox) is ignored, even if its selection was
 * retained from before the mode changed. An id in [alreadyConnected] is skipped first; then a
 * connection that needs a password prompt is skipped. Unknown selected ids are ignored.
 */
internal fun planMultiLaunch(
    orderedConnections: List<StoredConnection>,
    selectedIds: Set<String>,
    alreadyConnected: Set<String>,
): MultiLaunchPlan {
    val launches = mutableListOf<StoredConnection>()
    val skipped = mutableListOf<SkippedLaunch>()
    orderedConnections
        .filter { it.id in selectedIds && showsMultiLaunchCheckbox(it) }
        .forEach { connection ->
            when {
                connection.id in alreadyConnected -> skipped += SkippedLaunch(connection, MultiLaunchSkip.ALREADY_CONNECTED)
                connection.needsPasswordPrompt() -> skipped += SkippedLaunch(connection, MultiLaunchSkip.NEEDS_PASSWORD)
                else -> launches += connection
            }
        }
    return MultiLaunchPlan(launches, skipped)
}
