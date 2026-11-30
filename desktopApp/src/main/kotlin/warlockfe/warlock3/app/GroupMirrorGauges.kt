package warlockfe.warlock3.app

import kotlinx.serialization.json.JsonPrimitive

/** One window group's mirror numbers, read on the UI thread. */
internal data class GroupMirrorStat(
    val leaderPresent: Boolean,
    val liveSiblings: Int,
    val mirrorWindows: Int,
    val trackedSiblings: Int = 0,
)

/** Groups add up: leaderPresent is true when any group has a leader. */
internal fun combineMirrorStats(stats: List<GroupMirrorStat>): GroupMirrorStat =
    GroupMirrorStat(
        leaderPresent = stats.any { it.leaderPresent },
        liveSiblings = stats.sumOf { it.liveSiblings },
        mirrorWindows = stats.sumOf { it.mirrorWindows },
        trackedSiblings = stats.sumOf { it.trackedSiblings },
    )

/** Call on the UI thread. */
internal fun GameWindowGroup.mirrorStat(): GroupMirrorStat =
    GroupMirrorStat(
        leaderPresent = leaderTab != null,
        liveSiblings = siblingPanels().size,
        mirrorWindows = mirrors.value.size,
        trackedSiblings = trackedSiblingCount.get(),
    )

internal class GroupMirrorGauges(
    private val registry: MetricRegistry,
) {
    @Volatile private var stat: GroupMirrorStat? = null

    init {
        registry.declareCapability("groupMirror", false)
        registry.jsonGauge("groupMirror.leaderPresent") { stat?.let { JsonPrimitive(it.leaderPresent) } }
        registry.jsonGauge("groupMirror.liveSiblings") { stat?.let { JsonPrimitive(it.liveSiblings) } }
        registry.jsonGauge("groupMirror.mirrorWindows") { stat?.let { JsonPrimitive(it.mirrorWindows) } }
        registry.jsonGauge("groupMirror.trackedSiblings") { stat?.let { JsonPrimitive(it.trackedSiblings) } }
    }

    /** Call on the UI thread, once per sample. The capability turns true at the first publish. */
    fun update(groups: List<GroupMirrorStat>) {
        stat = combineMirrorStats(groups)
        registry.declareCapability("groupMirror", true)
    }
}
