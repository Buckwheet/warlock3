package warlockfe.warlock3.app

import warlockfe.warlock3.compose.model.GameScreen
import warlockfe.warlock3.compose.model.GameState
import warlockfe.warlock3.compose.ui.game.PanelSource

/** The panel source a tab offers its group: only a connected tab whose connection is not lost. */
internal fun defaultPanelSource(game: GameState): PanelSource? =
    (game.screen as? GameScreen.ConnectedGameState)?.viewModel?.takeUnless { it.connectionLost }
