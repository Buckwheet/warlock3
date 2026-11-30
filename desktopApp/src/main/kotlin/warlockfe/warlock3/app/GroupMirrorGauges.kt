package warlockfe.warlock3.app

import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import warlockfe.warlock3.compose.ui.game.GroupMirrorProfiling
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong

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

private const val MAX_MIRROR_NAMES = 32
private const val OTHER_NAME = "other"

/** Counts mirror work. Each reader keeps its own baseline, so one reader's read never resets another's count. */
internal class MirrorTally {
    private val recompositions = AtomicLong(0)
    private val recompositionBase = AtomicLong(0)
    private val panelUpdates = ConcurrentHashMap<String, AtomicLong>()
    private val panelBase = HashMap<String, Long>() // read only by the sampler thread

    @Volatile var lastRecompositions: Long = 0
        private set

    @Volatile var lastPanelUpdates: Map<String, Long> = emptyMap()
        private set

    fun recomposed() {
        recompositions.incrementAndGet()
    }

    fun panelUpdated(character: String) {
        val key = if (panelUpdates.containsKey(character) || panelUpdates.size < MAX_MIRROR_NAMES) character else OTHER_NAME
        panelUpdates.computeIfAbsent(key) { AtomicLong(0) }.incrementAndGet()
    }

    /** Sampler thread only. */
    fun recompositionsSinceLastRead(): Long {
        val now = recompositions.get()
        lastRecompositions = now - recompositionBase.getAndSet(now)
        return lastRecompositions
    }

    /** Sampler thread only: each name's count since its previous read. */
    fun panelUpdatesSinceLastRead(): Map<String, Long> {
        val out =
            panelUpdates.mapValues { (name, count) ->
                val now = count.get()
                val delta = now - (panelBase[name] ?: 0L)
                panelBase[name] = now
                delta
            }
        lastPanelUpdates = out
        return out
    }
}

/** What the Help -> Performance report prints: the last published stat and the last interval counts. Reading never drains. */
internal data class GroupMirrorReport(
    val stat: GroupMirrorStat?,
    val recompositions: Long,
    val panelUpdates: Map<String, Long>,
)

internal class GroupMirrorGauges(
    private val registry: MetricRegistry,
) {
    private val tally = MirrorTally()

    @Volatile private var stat: GroupMirrorStat? = null

    init {
        registry.declareCapability("groupMirror", false)
        registry.jsonGauge("groupMirror.leaderPresent") { stat?.let { JsonPrimitive(it.leaderPresent) } }
        registry.jsonGauge("groupMirror.liveSiblings") { stat?.let { JsonPrimitive(it.liveSiblings) } }
        registry.jsonGauge("groupMirror.mirrorWindows") { stat?.let { JsonPrimitive(it.mirrorWindows) } }
        registry.jsonGauge("groupMirror.trackedSiblings") { stat?.let { JsonPrimitive(it.trackedSiblings) } }
        registry.jsonGauge("groupMirror.mirrorRecompositions") { JsonPrimitive(tally.recompositionsSinceLastRead()) }
        registry.jsonGauge("groupMirror.panelUpdates") {
            buildJsonObject {
                val by = tally.panelUpdatesSinceLastRead()
                put("total", by.values.sum())
                putJsonObject("bySibling") {
                    by.forEach { (k, v) -> put(k, v) }
                }
            }
        }
    }

    internal fun report(): GroupMirrorReport = GroupMirrorReport(stat, tally.lastRecompositions, tally.lastPanelUpdates)

    /** Call on the UI thread, once per sample. The capability turns true at the first publish. */
    fun update(groups: List<GroupMirrorStat>) {
        stat = combineMirrorStats(groups)
        registry.declareCapability("groupMirror", true)
    }

    fun attachHooks(cleanups: MutableList<() -> Unit>) {
        GroupMirrorProfiling.onRecomposed = { tally.recomposed() }
        GroupMirrorProfiling.onPanelUpdate = { tally.panelUpdated(it) }
        cleanups += {
            GroupMirrorProfiling.onRecomposed = null
            GroupMirrorProfiling.onPanelUpdate = null
        }
    }
}
