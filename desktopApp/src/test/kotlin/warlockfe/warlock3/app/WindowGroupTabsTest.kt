package warlockfe.warlock3.app

import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.input.TextFieldState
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
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performTextInput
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
import androidx.room3.Room
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import kotlinx.io.files.Path
import kotlinx.io.files.SystemFileSystem
import warlockfe.warlock3.compose.AppContainer
import warlockfe.warlock3.compose.LocalTabVisible
import warlockfe.warlock3.compose.crash.CrashReporter
import warlockfe.warlock3.compose.crash.CrashReporting
import warlockfe.warlock3.compose.desktop.shim.WarlockDialog
import warlockfe.warlock3.compose.desktop.ui.TabGameContent
import warlockfe.warlock3.compose.desktop.ui.game.RequestEntryFocusOnSelection
import warlockfe.warlock3.compose.model.GameScreen
import warlockfe.warlock3.compose.model.GameState
import warlockfe.warlock3.compose.openPrefsDatabase
import warlockfe.warlock3.core.client.WarlockClient
import warlockfe.warlock3.core.prefs.PrefsDatabase
import warlockfe.warlock3.core.prefs.repositories.MainWindowBounds
import warlockfe.warlock3.core.util.SoundPlayer
import warlockfe.warlock3.core.util.WarlockDirs
import warlockfe.warlock3.wrayth.network.NetworkSocket
import java.nio.file.Files
import kotlin.test.AfterTest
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

    private fun checkingGroups(check: () -> Unit): MutableList<GameWindowGroup> =
        object : ArrayList<GameWindowGroup>() {
            override fun remove(element: GameWindowGroup) = super.remove(element).also { check() }
        }

    @Test
    fun `a suspended close clears stores, closes connections, and refuses tabs joined meanwhile`() =
        runBlocking {
            val (group, tabs) = twoTabs()
            val (first, second) = tabs
            assertSame(GameScreen.Dashboard, newTabGameState().screen)
            assertSame(group.dockHost(first), group.dockHost(first))
            assertNotSame(group.dockHost(first), group.dockHost(second))
            assertSame(group.dockHost(first), group.activeDockHost)
            group.selectTab(second)
            assertSame(group.dockHost(second), group.activeDockHost)
            group.selectTab(first)
            val models = tabs.associateWith { group.tracking(it) }
            val live = mutableSetOf(first)
            val late = GameState()
            val closingSecond = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            val job =
                launch {
                    group.closeTabs { tab ->
                        assertTrue(models.getValue(tab).cleared)
                        if (tab === second) closingSecond.complete(Unit).also { release.await() }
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
                    if (requestedBy.value ===
                        tab
                    ) {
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
    fun `a suspended close selects a live neighbour, saves its bounds, and stops retaining it`() =
        runBlocking {
            val tabs = List(2) { GameState() }
            val saved = mutableMapOf<String, MainWindowBounds>()
            val group =
                GameWindowGroup(
                    1,
                    tabs[0],
                    TabWindowBounds {
                        id,
                        value,
                        ->
                        saved[id] = value
                    },
                ).apply { addTab(tabs[1], select = false) }
            val (first, second) = tabs
            group.selectTab(second)
            group.bounds.resume(second, "A")
            group.bounds.sample((second to "A") to MainWindowBounds(10, 10, 900, 700))
            val closing = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            val groups = mutableListOf(group)
            val job =
                launch { WindowGroupCloser(groups, Any(), {}, {}).closeTab(second) { closing.complete(Unit).also { release.await() } } }
            closing.await()
            assertTrue(second.closing)
            assertSame(first, group.activeTab) // selected before the closed tab left composition
            assertEquals(listOf(first, second), group.tabs.toList()) // so the strip still lists both tabs
            group.selectTab(second)
            assertSame(first, group.activeTab) // and a closing tab cannot be selected again
            release.complete(Unit)
            job.join()
            assertEquals(listOf(first), group.tabs.toList())
            assertEquals(MainWindowBounds(10, 10, 900, 700), saved["A"]) // its last geometry was written
            assertNull(group.bounds.restore(second, "A") { null }) // and it is no longer retained
        }

    @AfterTest
    fun tearDown() = Dispatchers.resetMain()

    private fun appContainer(
        db: PrefsDatabase,
        io: CoroutineDispatcher,
    ): AppContainer {
        val tmp = System.getProperty("java.io.tmpdir")
        return AppContainer(
            db,
            WarlockDirs(tmp, tmp, tmp, tmp),
            SystemFileSystem,
            object : SoundPlayer {
                override suspend fun playSound(filename: String) = null
            },
            { throw UnsupportedOperationException() },
            CrashReporting(tmp, tmp, SystemFileSystem, NoopReporter, Dispatchers.Unconfined),
            io,
        )
    }

    private object NoopReporter : CrashReporter {
        override fun start(onReport: (eventId: String, json: String) -> Unit) = Unit

        override fun stop() = Unit
    }

    /** A real client whose connect never finishes, so a tab can close while its login is in flight. */
    private class GatedClient(
        private val delegate: WarlockClient,
    ) : WarlockClient by delegate {
        val connecting = CompletableDeferred<Unit>()
        var closed = false
            private set

        override suspend fun connect(key: String) = connecting.complete(Unit).let { awaitCancellation() }

        override fun close() {
            closed = true
            delegate.close()
        }
    }

    @Test
    fun `a closing tab waits for the game factory to discard a login it can no longer reach`() =
        runTest {
            Dispatchers.setMain(StandardTestDispatcher(testScheduler))
            val io = StandardTestDispatcher(testScheduler)
            val dir = Files.createTempDirectory("warlock-tab-close")
            val database = openPrefsDatabase(Path(dir.toString()), SystemFileSystem) { Room.databaseBuilder<PrefsDatabase>(name = it) }
            try {
                val container = appContainer(database, io)
                val registry = container.windowRegistryFactory.create()
                val client = GatedClient(container.warlockClientFactory.createClient(registry, NetworkSocket(io)))
                val tab = GameState()
                // Its store clear cancels the login without joining it; the factory says when it is done.
                val login =
                    CoroutineScope(SupervisorJob() + io).launch { container.gameViewModelFactory.connect(client, "key", registry, tab) }
                client.connecting.await()
                login.cancel()
                val groups = checkingGroups { assertTrue(client.closed, "the factory released the client before removal") }
                groups += GameWindowGroup(1, tab)
                WindowGroupCloser(groups, Any(), {}, {}).closeTab(tab) {}
                assertTrue(groups.isEmpty())

                // A destination login tracked on its view model scope, held before it registers with
                // the factory: only closeLogins can stop it, and its client must close before removal.
                val tracked = GameState()
                val live =
                    GatedClient(container.warlockClientFactory.createClient(container.windowRegistryFactory.create(), NetworkSocket(io)))
                val holder = object : ViewModel() {}
                tracked.trackLogin(holder.viewModelScope)
                holder.viewModelScope.launch {
                    try {
                        live.connect("key")
                    } finally {
                        live.close()
                    }
                }
                live.connecting.await()
                val trackedGroups = checkingGroups { assertTrue(live.closed, "the tracked login released its client before removal") }
                trackedGroups += GameWindowGroup(2, tracked)
                WindowGroupCloser(trackedGroups, Any(), {}, {}).closeTab(tracked) {}
                assertTrue(trackedGroups.isEmpty())
            } finally {
                database.close()
                dir.toFile().deleteRecursively()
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

    @Test
    fun `a hidden entry takes focus and typing when its tab is selected`() =
        runComposeUiTest {
            val visible = mutableStateOf(false)
            val focus = FocusRequester()
            val state = TextFieldState()
            setContent {
                CompositionLocalProvider(LocalTabVisible provides visible.value) {
                    BasicTextField(state = state, modifier = Modifier.focusRequester(focus))
                    RequestEntryFocusOnSelection(focus, visible.value)
                }
            }
            waitForIdle()
            onNode(hasSetTextAction()).assertIsNotFocused() // the background tab's request was denied
            visible.value = true
            waitForIdle()
            onNode(hasSetTextAction()).assertIsFocused() // selecting the tab asked again
            onNode(hasSetTextAction()).performTextInput("look")
            assertEquals("look", state.text.toString())
        }
}
