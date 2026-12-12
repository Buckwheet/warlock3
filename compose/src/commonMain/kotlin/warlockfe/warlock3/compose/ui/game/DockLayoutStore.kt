package warlockfe.warlock3.compose.ui.game

import kotlinx.coroutines.flow.StateFlow
import warlockfe.warlock3.compose.util.LatestValueWriter
import warlockfe.warlock3.core.prefs.repositories.CharacterSettingsRepository
import kotlin.concurrent.atomics.AtomicLong
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.concurrent.atomics.incrementAndFetch

// The compose-docking layout JSON for this character, one blob per character. Written debounced on
// every layout change; a window it does not know yet docks at its game-announced location.
const val DOCK_LAYOUT_KEY = "dockLayout"

// Where windows were when they were closed. Separate from the arrangement rather than folded
// into it, so an unreadable one costs only the memory and every layout already saved still reads.
const val DOCK_SPOTS_KEY = "dockSpots"

/**
 * Saves and loads the connected character's docking layout: the arrangement of its windows, and
 * where each closed window was.
 *
 * The layout is auto-saved, so two writes that finished out of order would leave the older
 * arrangement stored with nothing to correct it. Both writers - the bridge's debounced save and
 * [flush] when the game closes - go through one [LatestValueWriter], which keeps the newest layout
 * the last one written. It lives outside the composition so [flush] can write a layout the debounce
 * has not gotten to: an arrangement changed within a second of quitting would otherwise never reach
 * the database, the composition being torn down first.
 */
@OptIn(ExperimentalAtomicApi::class)
internal class DockLayoutStore(
    private val characterId: StateFlow<String?>,
    private val characterSettingsRepository: CharacterSettingsRepository,
) {
    private val layoutSeq = AtomicLong(0L)
    private val committedLayoutSeq = AtomicLong(0L)
    private val requiredLayoutSeq = AtomicLong(0L)

    // These hold how to encode the latest layout and spots rather than the JSON itself: the layout
    // changes every frame of a drag, and only the encoding the debounce or the close gets to is
    // worth making. Each encoding is made at most once, so a save that fails retries the same JSON:
    // encoding the spots marks them saved, and a second encoding would find nothing to save. The
    // spots encode to null when nothing changed since they were last saved.
    private val layoutWriter =
        LatestValueWriter<Pair<Long, Lazy<String>>> { (rev, json) ->
            save(DOCK_LAYOUT_KEY, json.value)
            committedLayoutSeq.store(rev)
        }

    // Saved on the same beat as the arrangement, and for the same reason.
    private val spotsWriter =
        LatestValueWriter<Pair<Long, Lazy<String?>>> { (_, spots) -> spots.value?.let { save(DOCK_SPOTS_KEY, it) } }

    // Held on the store so pending edits survive rapid tab switches.
    internal val spots = DockSpotMemory()
    var spotsMerged: Boolean = false
        private set

    fun mergeSpots(saved: String?): Boolean {
        if (spotsMerged) return false
        spots.restore(saved)
        spotsMerged = true
        return true
    }

    /**
     * The saved docking-layout JSON, or null when none has been saved yet. A change recorded and not
     * yet saved, by a docking state that has since left the composition, is saved first, so the
     * state that replaces it restores that change too.
     */
    suspend fun loadLayout(): String? {
        layoutWriter.flush()
        return load(DOCK_LAYOUT_KEY)
    }

    /** The saved closed-window spots, or null when none have been saved yet; see [loadLayout]. */
    suspend fun loadSpots(): String? {
        spotsWriter.flushIf { committedLayoutSeq.load() >= it.first }
        return load(DOCK_SPOTS_KEY)
    }

    /**
     * Records that the docking layout changed, with how to [encode] it as JSON for the next [flush]
     * to save. The caller records every change and flushes on a debounce, so a change the debounce
     * has not reached yet is still saved when the game closes.
     */
    fun recordLayout(encode: () -> String) {
        layoutWriter.record(layoutSeq.incrementAndFetch() to lazy(encode))
    }

    /**
     * Records how to [encode] where closed windows were, or null when that has not changed, so
     * reopening puts them back in a later session too. When [requireCommittedLayout] is true,
     * the removal is held until the latest recorded layout revision commits.
     */
    fun recordSpots(
        requireCommittedLayout: Boolean = false,
        encode: () -> String?,
    ) {
        if (requireCommittedLayout) {
            val target = layoutSeq.load()
            do {
                val current = requiredLayoutSeq.load()
            } while (current < target && !requiredLayoutSeq.compareAndSet(current, target))
        }
        spotsWriter.record(requiredLayoutSeq.load() to lazy(encode))
    }

    /** Saves the layout and spots recorded since they were last saved. */
    suspend fun flush() {
        while (true) {
            layoutWriter.flush()
            if (spotsWriter.flushIf { committedLayoutSeq.load() >= it.first }) return
        }
    }

    private suspend fun load(key: String): String? =
        characterId.value?.let { characterId ->
            characterSettingsRepository.get(characterId, key)
        }

    private suspend fun save(
        key: String,
        value: String,
    ) {
        characterId.value?.let { characterId ->
            characterSettingsRepository.save(characterId, key, value)
        }
    }
}
