package warlockfe.warlock3.compose.ui.game

/** The arranged order of the sibling mirrors, as sibling character names in dock order. In memory only. */
interface MirrorOrder {
    fun recorded(): List<String>

    fun record(names: List<String>)

    /** Where the mirror of the sibling [characterName] was last left, or null. In memory only; never saved. */
    fun spotOf(characterName: String): RememberedSpot? = null

    /** Remembers where the mirror of the sibling [characterName] was left. */
    fun recordSpot(
        characterName: String,
        spot: RememberedSpot,
    ) {}
}

/** Keeps no order: every mirror stays in tab order. */
object NoMirrorOrder : MirrorOrder {
    override fun recorded(): List<String> = emptyList()

    override fun record(names: List<String>) {}
}

/** The character name a mirror is keyed under; null when it has none (unset or blank). */
internal fun OpenGameWindow.mirrorKey(): String? = source?.characterName?.value?.takeIf { it.isNotBlank() }

/**
 * [mirrors] in the arranged order. A mirror whose character name is in [recorded] goes in that name's slot;
 * every other mirror goes after them, in its own (tab) order. A recorded name with no live mirror is ignored.
 */
fun applyMirrorOrder(
    mirrors: List<OpenGameWindow>,
    recorded: List<String>,
): List<OpenGameWindow> {
    val slots = recorded.distinct().withIndex().associate { (index, name) -> name to index }
    return mirrors.sortedBy { window -> window.mirrorKey()?.let { slots[it] } ?: Int.MAX_VALUE }
}

/**
 * The character names of the docked mirrors in [dockedNames] (dock order), read against the live [mirrors].
 * Null when a docked name has no live mirror: that layout is stale, so nothing should be recorded from it.
 * A live mirror with no character name contributes nothing.
 */
fun liveMirrorOrder(
    dockedNames: List<String>,
    mirrors: List<OpenGameWindow>,
): List<String>? {
    val byName = mirrors.associateBy { it.name }
    if (dockedNames.any { it !in byName }) return null
    return dockedNames.mapNotNull { byName.getValue(it).mirrorKey() }.distinct()
}
