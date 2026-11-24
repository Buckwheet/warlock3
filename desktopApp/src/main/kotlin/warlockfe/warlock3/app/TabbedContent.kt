package warlockfe.warlock3.app

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.key
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.lifecycle.ViewModelStoreOwner
import androidx.lifecycle.viewmodel.compose.LocalViewModelStoreOwner
import warlockfe.warlock3.compose.model.GameState

/**
 * Keeps every tab composed under [storeOf]'s store, hiding rather than disposing inactive ones:
 * Navigation 3 clears a destination's view model when it leaves composition, so disposing a tab
 * would drop its wizard's connection.
 */
@Composable
internal fun TabbedContent(
    tabs: List<GameState>,
    activeTab: GameState,
    storeOf: (GameState) -> ViewModelStoreOwner,
    content: @Composable (GameState) -> Unit,
) {
    Column(Modifier.fillMaxSize()) {
        tabs.forEach { tab ->
            key(tab) {
                Column(Modifier.then(if (tab === activeTab) Modifier.weight(1f) else Modifier.height(0.dp)).fillMaxWidth()) {
                    CompositionLocalProvider(LocalViewModelStoreOwner provides storeOf(tab)) { content(tab) }
                }
            }
        }
    }
}
