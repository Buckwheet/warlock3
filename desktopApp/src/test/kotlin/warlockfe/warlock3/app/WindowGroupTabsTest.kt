package warlockfe.warlock3.app

import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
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
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.compose.LocalViewModelStoreOwner
import androidx.lifecycle.viewmodel.compose.rememberViewModelStoreOwner
import androidx.lifecycle.viewmodel.compose.rememberViewModelStoreProvider
import androidx.lifecycle.viewmodel.compose.viewModel
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import warlockfe.warlock3.compose.desktop.shim.WarlockDialog
import warlockfe.warlock3.compose.desktop.ui.TabGameContent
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
        ViewModelProvider.create(viewModelStoreOwner(game), ViewModelProvider.NewInstanceFactory()).get(TrackingViewModel::class)

    private fun twoTabs(): Pair<GameWindowGroup, List<GameState>> {
        val tabs = List(2) { GameState() }
        return GameWindowGroup(1, tabs[0]).apply { addTab(tabs[1], select = false) } to tabs
    }

    @Test
    fun `a suspended close clears stores, closes connections, and refuses tabs joined meanwhile`() =
        runBlocking {
            val (group, tabs) = twoTabs()
            val (first, second) = tabs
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
            assertTrue(live.isEmpty()) // the first connection closed before the second held it
            group.addTab(late)
            assertFalse(late in group.tabs)
            release.complete(Unit)
            job.join()
            assertTrue(group.tabs.isEmpty())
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
    fun `a hidden tab keeps its store, cannot take focus, and defers its dialog until selected`() =
        runComposeUiTest {
            val (group, tabs) = twoTabs()
            val (first, second) = tabs
            val active = mutableStateOf(first)
            val connected = mutableStateOf(false)
            val requestedBy = mutableStateOf<GameState?>(null)
            val models = mutableMapOf<GameState, TrackingViewModel>()
            var backgroundGranted: Boolean? = null
            var openedFor: GameState? = null
            setContent {
                TabbedContent(group.tabs, active.value, group::viewModelStoreOwner) { tab ->
                    val provider = rememberViewModelStoreProvider(LocalViewModelStoreOwner.current)
                    CompositionLocalProvider(LocalViewModelStoreOwner provides rememberViewModelStoreOwner(provider)) {
                        models[tab] = viewModel { TrackingViewModel() }
                    }
                    if (requestedBy.value === tab) {
                        WarlockDialog(title = "Request", onCloseRequest = {}, host = { openedFor = tab }) { error("hidden") }
                    }
                    val requester = remember { FocusRequester() }
                    Box(
                        Modifier
                            .testTag(if (tab === first) "first" else "second")
                            .size(8.dp)
                            .focusRequester(requester)
                            .focusable(),
                    )
                    LaunchedEffect(tab, connected.value) {
                        if (tab === second && connected.value) backgroundGranted = requester.requestFocus()
                    }
                }
            }
            waitForIdle()
            onNodeWithTag("first").requestFocus()
            val wizard = models.getValue(first)
            connected.value = true
            requestedBy.value = second
            waitForIdle()
            assertEquals(false, backgroundGranted)
            assertNull(openedFor)
            onNodeWithTag("first").assertIsFocused()
            onNodeWithTag("second").assertIsNotFocused()
            active.value = second
            waitForIdle()
            assertFalse(wizard.cleared)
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
    fun `a store-owned login finishes releasing its socket before its tab is removed`() =
        runTest {
            Dispatchers.setMain(StandardTestDispatcher(testScheduler))
            try {
                var socketClosed = false
                val tab = GameState()
                val groups =
                    object : ArrayList<GameWindowGroup>() {
                        override fun remove(element: GameWindowGroup) =
                            super.remove(element).also { assertTrue(socketClosed, "cleanup finished before removal") }
                    }
                groups += GameWindowGroup(1, tab)
                val model = groups[0].tracking(tab)
                val started = CompletableDeferred<Unit>()
                val release = CompletableDeferred<Unit>()
                // A dashboard or wizard login owns its socket before GameViewModelFactory.connect.
                model.viewModelScope.launch {
                    tab.runLogin {
                        started.complete(Unit)
                        try {
                            release.await()
                        } finally {
                            socketClosed = true
                        }
                    }
                }
                started.await()
                // No cancelAndJoin: clearing the store cancels the login; the closer must await it.
                WindowGroupCloser(groups, Any(), {}, {}).closeTab(tab) {}
                assertTrue(socketClosed)
                assertTrue(groups.isEmpty())
            } finally {
                Dispatchers.resetMain()
            }
        }

    @Test
    fun `a hidden tab keeps its game view composed so its dock state survives a switch`() =
        runComposeUiTest {
            val visible = mutableStateOf(true)
            var created = 0
            var disposed = 0
            setContent {
                TabGameContent(visible.value) {
                    remember { created++ }
                    DisposableEffect(Unit) { onDispose { disposed++ } }
                }
            }
            waitForIdle()
            assertEquals(1, created)
            visible.value = false
            waitForIdle()
            visible.value = true
            waitForIdle()
            assertEquals(1, created) // the live dock arrangement and its debounced save survive
            assertEquals(0, disposed)
        }
}
