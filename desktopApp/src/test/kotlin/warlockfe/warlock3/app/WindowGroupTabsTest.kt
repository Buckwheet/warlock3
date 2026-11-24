package warlockfe.warlock3.app

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.runComposeUiTest
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewmodel.compose.LocalViewModelStoreOwner
import androidx.lifecycle.viewmodel.compose.rememberViewModelStoreOwner
import androidx.lifecycle.viewmodel.compose.rememberViewModelStoreProvider
import androidx.lifecycle.viewmodel.compose.viewModel
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import warlockfe.warlock3.compose.model.GameScreen
import warlockfe.warlock3.compose.model.GameState
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertNotSame
import kotlin.test.assertSame
import kotlin.test.assertTrue

@OptIn(ExperimentalTestApi::class)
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

    @Test
    fun `a tab added while the window close is suspended is refused`() =
        runBlocking {
            val first = GameState()
            val late = GameState()
            val group = GameWindowGroup(id = 1, initialTab = first)
            val closing = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            val job =
                launch {
                    group.closeTabs {
                        closing.complete(Unit)
                        release.await()
                    }
                }
            closing.await()
            group.addTab(late)
            assertFalse(late in group.tabs)
            release.complete(Unit)
            job.join()
            assertTrue(group.tabs.isEmpty())
        }

    @Test
    fun `a destination view model survives a tab switch and clears when its tab closes`() =
        runComposeUiTest {
            val group = GameWindowGroup(id = 1, initialTab = GameState()).apply { addTab(GameState()) }
            val (first, second) = group.tabs
            val active = mutableStateOf(first)
            val models = mutableMapOf<GameState, TrackingViewModel>()
            setContent {
                TabbedContent(group.tabs, active.value, group::viewModelStoreOwner) { tab ->
                    // A destination store, as Navigation 3 nests one under the tab's store.
                    val provider = rememberViewModelStoreProvider(LocalViewModelStoreOwner.current)
                    CompositionLocalProvider(LocalViewModelStoreOwner provides rememberViewModelStoreOwner(provider)) {
                        models[tab] = viewModel { TrackingViewModel() }
                    }
                }
            }
            waitForIdle()
            val wizard = models.getValue(first)
            active.value = second
            waitForIdle()
            assertFalse(wizard.cleared)
            active.value = first
            waitForIdle()
            assertSame(wizard, models[first])
            group.closeTab(first)
            waitForIdle()
            assertTrue(wizard.cleared)
        }
}
