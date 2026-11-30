package warlockfe.warlock3.compose.ui.game

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.drop
import kotlin.concurrent.Volatile

/** Hooks the desktop app sets to count mirror work; null means nobody is counting. */
object GroupMirrorProfiling {
    // One call per composition of a mirrored window's content.
    @Volatile
    var onRecomposed: (() -> Unit)? = null

    // One call per change of the mirrored panel's objects, with the sibling's character name ("" when unknown).
    @Volatile
    var onPanelUpdate: ((String) -> Unit)? = null

    internal fun recomposed() {
        onRecomposed?.invoke()
    }

    /** Collects [objects] and reports every change; the value present when collection starts is not an update. Returns at once for a null flow. */
    internal suspend fun watchPanel(
        objects: Flow<*>?,
        characterName: () -> String?,
    ) {
        objects?.drop(1)?.collect { onPanelUpdate?.invoke(characterName().orEmpty()) }
    }
}
