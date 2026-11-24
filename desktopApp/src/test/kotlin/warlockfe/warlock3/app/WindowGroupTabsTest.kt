package warlockfe.warlock3.app

import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import warlockfe.warlock3.compose.model.GameScreen
import warlockfe.warlock3.compose.model.GameState
import kotlin.test.Test
import kotlin.test.assertNotSame
import kotlin.test.assertSame
import kotlin.test.assertTrue

class WindowGroupTabsTest {
    class TrackingViewModel : ViewModel() {
        var cleared = false

        override fun onCleared() = run { cleared = true }
    }

    private fun GameWindowGroup.trackingViewModel(game: GameState): TrackingViewModel =
        ViewModelProvider
            .create(viewModelStoreOwner(game), ViewModelProvider.NewInstanceFactory())
            .get(TrackingViewModel::class)

    @Test
    fun `closing a window clears every tab store, active or not`() {
        val tabs = List(3) { GameState() }
        val group = GameWindowGroup(id = 1, initialTab = tabs.first())
        tabs.drop(1).forEach { group.addTab(it, select = false) }
        val models = tabs.map { group.trackingViewModel(it) }
        group.selectTab(tabs[1])
        group.closeAll()
        assertTrue(group.tabs.isEmpty() && models.all { it.cleared })
    }

    @Test
    fun `a new tab opens on the dashboard without auto-connecting`() {
        val tab = newTabGameState()
        assertSame(GameScreen.Dashboard, tab.screen)
        assertTrue(tab.autoConnectAttempted)
        assertNotSame(tab, newTabGameState())
    }
}
