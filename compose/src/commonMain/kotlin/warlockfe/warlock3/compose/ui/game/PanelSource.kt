package warlockfe.warlock3.compose.ui.game

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import warlockfe.warlock3.compose.ui.window.WindowUiState
import warlockfe.warlock3.core.client.PanelObject
import warlockfe.warlock3.core.client.WarlockAction
import warlockfe.warlock3.core.client.WarlockMenuData

/** What a window group reads from a tab it does not show: its character name, panel objects, and all announced windows. */
interface PanelSource {
    val characterName: StateFlow<String?>

    fun panelObjects(id: String): StateFlow<List<PanelObject>>

    /**
     * Every window the source's game has announced: how a group finds a sibling's own UberBar window.
     * A copied [WindowUiState] shares its `windowInfo` state and its `ComposePanelState` with the source.
     */
    val windowUiStates: StateFlow<List<WindowUiState>>

    val menuData: StateFlow<WarlockMenuData?>

    fun onWindowAction(action: WarlockAction): Int?

    /** Active character indicators (e.g. `"dead"`). */
    val indicators: StateFlow<Set<String>>
        get() = EMPTY_INDICATORS

    /** The game's id for the room the character is in, from Wrayth's `<nav rm>`. */
    val roomId: StateFlow<String?>
        get() = EMPTY_ROOM_ID
}

private val EMPTY_INDICATORS = MutableStateFlow<Set<String>>(emptySet())

private val EMPTY_ROOM_ID = MutableStateFlow<String?>(null)

/** The name prefix of a window the group mirrors into the leader's dock; never a name the game announces. */
const val GROUP_MIRROR_PREFIX = "group-uberbar-"
