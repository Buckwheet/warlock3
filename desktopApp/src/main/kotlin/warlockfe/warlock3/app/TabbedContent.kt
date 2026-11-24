package warlockfe.warlock3.app

import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.key
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.snapshotFlow
import androidx.lifecycle.ViewModelStoreOwner
import androidx.lifecycle.viewmodel.compose.LocalViewModelStoreOwner
import warlockfe.warlock3.compose.desktop.ui.game.DesktopDockHost
import warlockfe.warlock3.compose.desktop.ui.game.DetachedWindowsForTab
import warlockfe.warlock3.compose.desktop.ui.game.LocalDesktopDockHost
import warlockfe.warlock3.compose.model.GameScreen
import warlockfe.warlock3.compose.model.GameState
import warlockfe.warlock3.compose.ui.game.GameViewModel

/** Draws only the selected tab; its stores, connection and dock host stay with the owning group. */
@Composable
internal fun TabbedContent(
    activeTab: GameState,
    storeOf: (GameState) -> ViewModelStoreOwner,
    dockHostOf: (GameState) -> DesktopDockHost? = { null },
    onTabMount: (GameState) -> Unit = {},
    onTabUnmount: (GameState) -> Unit = {},
    content: @Composable (GameState) -> Unit,
) {
    if (activeTab.closing) return // its store is already cleared; composing it would start it again
    // Composition is what retires a selected tab's destinations; the group needs to know which tab
    // it has actually released, not merely which one the group has selected.
    val mount = rememberUpdatedState(onTabMount)
    val unmount = rememberUpdatedState(onTabUnmount)
    key(activeTab) {
        DisposableEffect(activeTab) {
            mount.value(activeTab)
            onDispose { unmount.value(activeTab) }
        }
        CompositionLocalProvider(
            LocalViewModelStoreOwner provides storeOf(activeTab),
            LocalDesktopDockHost provides dockHostOf(activeTab),
        ) { content(activeTab) }
    }
}

/**
 * Draws the panes [activeTab] has torn off [group]'s dock, and nothing once either it or the window
 * starts closing. A close suspends in its teardown; a pane still mounted could be moved after the
 * close has already flushed the layout it belongs to.
 */
@Composable
internal fun GroupDetachedWindows(
    group: GameWindowGroup,
    activeTab: GameState,
    viewModel: GameViewModel?,
    content: @Composable (GameViewModel, DesktopDockHost) -> Unit,
) {
    if (group.closing || activeTab.closing) return
    val dockHost = group.dockHost(activeTab)
    if (viewModel != null && dockHost.hasStateFrom(viewModel)) {
        DetachedWindowsForTab(activeTab, viewModel) { content(viewModel, dockHost) }
    }
}

@Composable
internal fun TrackTabDestinations(group: GameWindowGroup) {
    LaunchedEffect(group) {
        val screens = mutableMapOf<GameState, GameScreen>()
        snapshotFlow { group.tabs.map { it to it.screen } }.collect { tabs ->
            screens.keys.retainAll(tabs.map { it.first }.toSet())
            tabs.filterNot { it.first.closing }.forEach { (tab, screen) ->
                screens.put(tab, screen)?.let { group.reconcileDestinations(tab, it) }
            }
        }
    }
}
