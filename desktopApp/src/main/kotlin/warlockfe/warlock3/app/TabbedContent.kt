package warlockfe.warlock3.app

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.key
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.unit.dp
import androidx.lifecycle.ViewModelStoreOwner
import androidx.lifecycle.viewmodel.compose.LocalViewModelStoreOwner
import warlockfe.warlock3.compose.LocalTabVisible
import warlockfe.warlock3.compose.desktop.shim.LocalWindowActive
import warlockfe.warlock3.compose.desktop.ui.game.DesktopDockHost
import warlockfe.warlock3.compose.desktop.ui.game.LocalDesktopDockHost
import warlockfe.warlock3.compose.model.GameState

/** Keeps every tab composed so its destination store survives, hiding inactive ones and denying them focus. */
@Composable
internal fun TabbedContent(
    tabs: List<GameState>,
    activeTab: GameState,
    storeOf: (GameState) -> ViewModelStoreOwner,
    dockHostOf: (GameState) -> DesktopDockHost? = { null },
    content: @Composable (GameState) -> Unit,
) {
    Column(Modifier.fillMaxSize()) {
        tabs.forEach { tab ->
            // Closing tabs leave composition before their store is cleared, so a switch cannot recreate it.
            if (tab.closing) return@forEach
            key(tab) {
                val active = tab === activeTab
                Column(
                    (if (active) Modifier.weight(1f) else Modifier.height(0.dp))
                        .fillMaxWidth()
                        .then(if (active) Modifier else Modifier.focusProperties { canFocus = false }),
                ) {
                    CompositionLocalProvider(
                        LocalViewModelStoreOwner provides storeOf(tab),
                        LocalDesktopDockHost provides dockHostOf(tab),
                        // A hidden tab may keep its session and stores, but not its chrome or dialogs.
                        LocalWindowActive provides active,
                        LocalTabVisible provides active,
                    ) { content(tab) }
                }
            }
        }
    }
}
