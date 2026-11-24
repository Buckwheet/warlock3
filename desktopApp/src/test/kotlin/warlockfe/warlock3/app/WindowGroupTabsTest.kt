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
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewmodel.compose.LocalViewModelStoreOwner
import androidx.lifecycle.viewmodel.compose.rememberViewModelStoreOwner
import androidx.lifecycle.viewmodel.compose.rememberViewModelStoreProvider
import androidx.lifecycle.viewmodel.compose.viewModel
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import warlockfe.warlock3.compose.desktop.shim.LocalWindowActive
import warlockfe.warlock3.compose.desktop.shim.WarlockDialog
import warlockfe.warlock3.compose.model.GameScreen
import warlockfe.warlock3.compose.model.GameState
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotSame
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

@OptIn(ExperimentalTestApi::class)
class WindowGroupTabsTest {
    class TrackingViewModel : ViewModel() {
        var cleared = false

        override fun onCleared() = run { cleared = true }
    }

    private fun GameWindowGroup.tracking(game: GameState): TrackingViewModel =
        ViewModelProvider
            .create(viewModelStoreOwner(game), ViewModelProvider.NewInstanceFactory())
            .get(TrackingViewModel::class)

    private fun twoTabs(): Pair<GameWindowGroup, List<GameState>> {
        val tabs = List(2) { GameState() }
        return GameWindowGroup(1, tabs[0]).apply { addTab(tabs[1], select = false) } to tabs
    }

    @Test
    fun `a suspended close refuses tabs, closes a connection published meanwhile, and stops logins first`() =
        runBlocking {
            val (group, tabs) = twoTabs()
            val (first, second) = tabs
            // A manually opened tab shows the dashboard and never auto-connects.
            assertSame(GameScreen.Dashboard, newTabGameState().screen)
            val models = tabs.associateWith { group.tracking(it) }
            val live = mutableSetOf(first)
            val late = GameState()
            val closingSecond = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            val job =
                launch {
                    group.closeTabs { tab ->
                        assertTrue(models.getValue(tab).cleared)
                        if (tab === second) {
                            closingSecond.complete(Unit)
                            release.await()
                        }
                        live.remove(tab)
                    }
                }
            closingSecond.await()
            // The hidden tab's wizard finishes logging in, and a new tab asks to join.
            live.add(first)
            group.addTab(late)
            assertFalse(late in group.tabs)
            release.complete(Unit)
            job.join()
            assertTrue(live.isEmpty() && group.tabs.isEmpty())
        }

    @Test
    fun `each tab has its own dock host and the active tab picks it`() {
        val (group, tabs) = twoTabs()
        val (first, second) = tabs
        assertSame(group.dockHost(first), group.dockHost(first))
        assertNotSame(group.dockHost(first), group.dockHost(second))
        assertSame(group.dockHost(first), group.activeDockHost)
        group.selectTab(second)
        assertSame(group.dockHost(second), group.activeDockHost)
    }

    @Test
    fun `a hidden tab keeps its destination store but cannot take keyboard focus`() =
        runComposeUiTest {
            val (group, tabs) = twoTabs()
            val (first, second) = tabs
            val active = mutableStateOf(first)
            val connected = mutableStateOf(false)
            val models = mutableMapOf<GameState, TrackingViewModel>()
            var backgroundGranted: Boolean? = null
            setContent {
                TabbedContent(group.tabs, active.value, group::viewModelStoreOwner) { tab ->
                    // A destination store, as Navigation 3 nests one under the tab's store.
                    val provider = rememberViewModelStoreProvider(LocalViewModelStoreOwner.current)
                    CompositionLocalProvider(LocalViewModelStoreOwner provides rememberViewModelStoreOwner(provider)) {
                        models[tab] = viewModel { TrackingViewModel() }
                    }
                    val requester = remember { FocusRequester() }
                    val focus = Modifier.testTag(if (tab === first) "first" else "second").size(8.dp)
                    Box(focus.focusRequester(requester).focusable())
                    // A connection finishing in the hidden tab asks for focus, like the entry.
                    LaunchedEffect(tab, connected.value) {
                        if (tab === second && connected.value) backgroundGranted = requester.requestFocus()
                    }
                }
            }
            waitForIdle()
            onNodeWithTag("first").requestFocus()
            val wizard = models.getValue(first)
            connected.value = true
            waitForIdle()
            assertEquals(false, backgroundGranted)
            onNodeWithTag("first").assertIsFocused()
            onNodeWithTag("second").assertIsNotFocused()
            // Switching away must not clear the hidden tab's destination store.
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

    @Test
    fun `only the active tab's window is active`() =
        runComposeUiTest {
            val (group, tabs) = twoTabs()
            val active = mutableStateOf(tabs[0])
            val seen = mutableMapOf<GameState, Boolean>()
            setContent {
                TabbedContent(group.tabs, active.value, group::viewModelStoreOwner) { tab ->
                    seen[tab] = LocalWindowActive.current
                }
            }
            waitForIdle()
            assertEquals(listOf(true, false), listOf(seen[tabs[0]], seen[tabs[1]]))
            active.value = tabs[1]
            waitForIdle()
            assertEquals(listOf(false, true), listOf(seen[tabs[0]], seen[tabs[1]]))
        }

    @Test
    fun `a dialog in a hidden tab does not open`() =
        runComposeUiTest {
            var composed = false
            setContent {
                CompositionLocalProvider(LocalWindowActive provides false) {
                    WarlockDialog(title = "Hidden", onCloseRequest = {}) { composed = true }
                }
            }
            waitForIdle()
            assertFalse(composed)
        }

    @Test
    fun `a dialog requested by a hidden tab opens once that tab is selected`() =
        runComposeUiTest {
            val (group, tabs) = twoTabs()
            val active = mutableStateOf(tabs[0])
            val requestedBy = mutableStateOf<GameState?>(null)
            var openedFor: GameState? = null
            setContent {
                TabbedContent(group.tabs, active.value, group::viewModelStoreOwner) { tab ->
                    // The request outlives hiding; the guard WarlockDialog checks defers it until selection.
                    if (requestedBy.value === tab && LocalWindowActive.current) openedFor = tab
                }
            }
            requestedBy.value = tabs[1]
            waitForIdle()
            assertNull(openedFor)
            active.value = tabs[1]
            waitForIdle()
            assertSame(tabs[1], openedFor)
        }

    @Test
    fun `closing a tab waits for a login that is still publishing before it removes the window`() =
        runBlocking {
            val tab = GameState()
            val groups = mutableListOf(GameWindowGroup(1, tab))
            var exited = false
            val closer = WindowGroupCloser(groups, Any(), {}, { exited = true })
            val events = mutableListOf<String>()
            val loginStarted = CompletableDeferred<Unit>()
            // Clearing the tab's store stops this login; the connection it already opened closes
            // in an uncancelled tail, so teardown must wait for that before removing the window.
            val login =
                launch(Dispatchers.Default) {
                    assertTrue(tab.beginConnect())
                    try {
                        loginStarted.complete(Unit)
                        withContext(NonCancellable) {
                            delay(100)
                            events += "client closed"
                        }
                    } finally {
                        tab.endConnect()
                    }
                }
            loginStarted.await()
            closer.closeTab(tab) {
                assertFalse(groups.isEmpty()) // still there: the connection closes before removal
                events += "connection closed"
            }
            login.join()
            assertEquals(listOf("client closed", "connection closed"), events)
            assertTrue(groups.isEmpty())
            assertTrue(exited)
        }

    @Test
    fun `a screen published after its window closed is refused`() =
        runBlocking {
            val (group, tabs) = twoTabs()
            val models = tabs.associateWith { group.tracking(it) }
            group.closeTabs { }
            assertTrue(models.values.all { it.cleared })
            assertTrue(tabs.all { it.closing })
            tabs.forEach { it.setScreen(GameScreen.NewGameState) }
            assertEquals(List(tabs.size) { GameScreen.Dashboard }, tabs.map { it.screen })
        }
}
