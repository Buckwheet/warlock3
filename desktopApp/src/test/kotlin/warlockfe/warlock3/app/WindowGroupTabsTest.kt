package warlockfe.warlock3.app

import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.assertIsNotFocused
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.requestFocus
import androidx.compose.ui.test.runComposeUiTest
import androidx.compose.ui.unit.dp
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewmodel.compose.LocalViewModelStoreOwner
import androidx.lifecycle.viewmodel.compose.rememberViewModelStoreOwner
import androidx.lifecycle.viewmodel.compose.rememberViewModelStoreProvider
import androidx.lifecycle.viewmodel.compose.viewModel
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import warlockfe.warlock3.compose.desktop.shim.LocalWindowActive
import warlockfe.warlock3.compose.model.GameScreen
import warlockfe.warlock3.compose.model.GameState
import warlockfe.warlock3.compose.ui.game.GameViewModelFactory
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

@OptIn(ExperimentalTestApi::class)
class WindowGroupTabsTest {
    class TrackingViewModel : ViewModel() {
        var cleared = false

        override fun onCleared() {
            cleared = true
        }
    }

    private fun twoTabs(): Pair<GameWindowGroup, List<GameState>> {
        val tabs = List(2) { GameState() }
        return GameWindowGroup(1, tabs[0]).apply { addTab(tabs[1], select = false) } to tabs
    }

    @Test
    fun `a hidden tab keeps its store but is inactive, unfocusable, and defers its dialog`() =
        runComposeUiTest {
            val (group, tabs) = twoTabs()
            val (first, second) = tabs
            val active = mutableStateOf(first)
            val connected = mutableStateOf(false)
            val requestedBy = mutableStateOf<GameState?>(null)
            val models = mutableMapOf<GameState, TrackingViewModel>()
            val seen = mutableMapOf<GameState, Boolean>()
            var backgroundGranted: Boolean? = null
            var openedFor: GameState? = null
            setContent {
                TabbedContent(group.tabs, active.value, group::viewModelStoreOwner) { tab ->
                    // A destination store, as Navigation 3 nests one under the tab's store.
                    val provider = rememberViewModelStoreProvider(LocalViewModelStoreOwner.current)
                    CompositionLocalProvider(LocalViewModelStoreOwner provides rememberViewModelStoreOwner(provider)) {
                        models[tab] = viewModel { TrackingViewModel() }
                    }
                    seen[tab] = LocalWindowActive.current
                    // The request outlives hiding; the guard WarlockDialog checks defers it until selection.
                    if (requestedBy.value === tab && LocalWindowActive.current) openedFor = tab
                    val requester = remember { FocusRequester() }
                    Box(
                        Modifier
                            .testTag(if (tab === first) "first" else "second")
                            .size(8.dp)
                            .focusRequester(requester)
                            .focusable(),
                    )
                    // A connection finishing in the hidden tab asks for focus, like the entry.
                    LaunchedEffect(tab, connected.value) {
                        if (tab === second && connected.value) backgroundGranted = requester.requestFocus()
                    }
                }
            }
            waitForIdle()
            assertEquals(listOf(true, false), listOf(seen[first], seen[second]))
            onNodeWithTag("first").requestFocus()
            val wizard = models.getValue(first)
            connected.value = true
            requestedBy.value = second
            waitForIdle()
            assertEquals(false, backgroundGranted)
            assertNull(openedFor)
            onNodeWithTag("first").assertIsFocused()
            onNodeWithTag("second").assertIsNotFocused()
            // Switching away must not clear the hidden tab's destination store.
            active.value = second
            waitForIdle()
            assertFalse(wizard.cleared)
            assertEquals(listOf(false, true), listOf(seen[first], seen[second]))
            assertSame(second, openedFor)
            active.value = first
            waitForIdle()
            assertSame(wizard, models[first])
            group.closeTab(first)
            waitForIdle()
            assertTrue(wizard.cleared)
        }

    @Test
    fun `switching to a closing tab does not recreate its store`() =
        runComposeUiTest {
            val (group, tabs) = twoTabs()
            val active = mutableStateOf(tabs[0])
            val models = mutableMapOf<GameState, TrackingViewModel>()
            var created = 0
            setContent {
                TabbedContent(group.tabs, active.value, group::viewModelStoreOwner) { tab ->
                    models[tab] = viewModel { TrackingViewModel().also { created++ } }
                }
            }
            waitForIdle()
            assertEquals(2, created)
            group.clearStore(tabs[1]) // clearing stops its login; removal waits for that cleanup
            assertTrue(models.getValue(tabs[1]).cleared)
            active.value = tabs[1]
            waitForIdle()
            assertEquals(2, created) // composing it again would start another login
        }

    @Test
    fun `a delayed publication closes its client before the tab is torn down`() =
        runBlocking {
            val tab = GameState()
            var closed = false
            val groups =
                object : ArrayList<GameWindowGroup>() {
                    override fun remove(element: GameWindowGroup): Boolean {
                        assertTrue(closed) // cleanup finished before the tab was removed
                        return super.remove(element)
                    }
                }
            groups += GameWindowGroup(1, tab)
            var exited = false
            val closer = WindowGroupCloser(groups, Any(), {}, { exited = true })
            val started = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            val login =
                launch {
                    GameViewModelFactory.publish(
                        gameState = tab,
                        start = {
                            started.complete(Unit)
                            release.await()
                        },
                        show = { tab.setScreen(GameScreen.NewGameState) },
                        discard = { closed = true },
                    )
                }
            started.await()
            val closing = CompletableDeferred<Unit>()
            val close = launch { closer.closeTab(tab) { closing.complete(Unit) } }
            closing.await()
            assertFalse(close.isCompleted) // the login has not published yet
            release.complete(Unit)
            close.join()
            login.join()
            tab.setScreen(GameScreen.NewGameState) // a screen published after the close is dropped
            assertEquals(GameScreen.Dashboard, tab.screen)
            assertFalse(tab.beginConnect()) // and closing never becomes registrable again
            assertTrue(closed && exited && groups.isEmpty())
        }
}
