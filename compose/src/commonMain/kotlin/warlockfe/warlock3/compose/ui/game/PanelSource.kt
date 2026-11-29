package warlockfe.warlock3.compose.ui.game

import kotlinx.coroutines.flow.StateFlow
import warlockfe.warlock3.core.client.PanelObject

/** What a window group reads from a tab it does not show: its character name and panel objects, never its text. */
interface PanelSource {
    val characterName: StateFlow<String?>

    fun panelObjects(id: String): StateFlow<List<PanelObject>>
}
