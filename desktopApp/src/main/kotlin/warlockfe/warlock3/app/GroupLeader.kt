package warlockfe.warlock3.app

import kotlinx.coroutines.flow.StateFlow
import warlockfe.warlock3.compose.model.GameScreen
import warlockfe.warlock3.compose.model.GameState
import warlockfe.warlock3.compose.ui.game.PanelSource
import warlockfe.warlock3.core.client.PanelObject

/** The panel source a tab offers its group: only a connected tab whose connection is not lost. */
internal fun defaultPanelSource(game: GameState): PanelSource? =
    (game.screen as? GameScreen.ConnectedGameState)?.viewModel?.takeUnless { it.connectionLost }

/** The panel ids a group reads from each sibling by default. */
internal val GROUP_PANEL_IDS: List<String> = listOf("minivitals")

/** One sibling's live projection: its name and panel flows, never copies of their contents. */
internal data class SiblingPanels(
    val tab: GameState,
    val characterName: StateFlow<String?>,
    val panels: Map<String, StateFlow<List<PanelObject>>>,
)
