package warlockfe.warlock3.app

import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.key
import androidx.lifecycle.ViewModelStoreOwner
import androidx.lifecycle.viewmodel.compose.LocalViewModelStoreOwner
import warlockfe.warlock3.compose.desktop.ui.game.DesktopDockHost
import warlockfe.warlock3.compose.desktop.ui.game.LocalDesktopDockHost
import warlockfe.warlock3.compose.model.GameState

/**
 * Draws only the selected tab, so a background tab contributes nothing to the layout or its
 * semantics. What the hidden UI was using - its view-model stores, navigation stores, connection
 * and dock host - stays with the [GameWindowGroup] that owns the tab.
 */
@Composable
internal fun TabbedContent(
    activeTab: GameState,
    storeOf: (GameState) -> ViewModelStoreOwner,
    dockHostOf: (GameState) -> DesktopDockHost? = { null },
    content: @Composable (GameState) -> Unit,
) {
    if (activeTab.closing) return // its store is already cleared; composing it would start it again
    key(activeTab) {
        CompositionLocalProvider(
            LocalViewModelStoreOwner provides storeOf(activeTab),
            LocalDesktopDockHost provides dockHostOf(activeTab),
        ) { content(activeTab) }
    }
}
