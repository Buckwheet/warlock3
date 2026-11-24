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
import androidx.room3.Room
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withContext
import kotlinx.io.files.Path
import kotlinx.io.files.SystemFileSystem
import warlockfe.warlock3.compose.AppContainer
import warlockfe.warlock3.compose.crash.CrashReporter
import warlockfe.warlock3.compose.crash.CrashReporting
import warlockfe.warlock3.compose.desktop.shim.WarlockDialog
import warlockfe.warlock3.compose.model.GameScreen
import warlockfe.warlock3.compose.model.GameState
import warlockfe.warlock3.compose.openPrefsDatabase
import warlockfe.warlock3.core.client.WarlockClient
import warlockfe.warlock3.core.client.WarlockSocket
import warlockfe.warlock3.core.prefs.PrefsDatabase
import warlockfe.warlock3.core.util.SoundPlayer
import warlockfe.warlock3.core.util.WarlockDirs
import java.nio.file.Files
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
            // The first tab's connection closed before the second one held the close open.
            assertTrue(live.isEmpty())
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
                        // The production dialog's own guard decides whether the host opens.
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

    private class GatedClient(
        private val client: WarlockClient,
        private val started: CompletableDeferred<Unit>,
        private val release: CompletableDeferred<Unit>,
    ) : WarlockClient by client {
        override suspend fun connect(key: String) {
            started.complete(Unit)
            withContext(NonCancellable) { release.await() }
        }
    }

    @Test
    fun `tab teardown waits for the login it owns to close its client`() =
        runBlocking {
            Dispatchers.setMain(StandardTestDispatcher())
            val dir = Path(Files.createTempDirectory("warlock-tabs").toString())
            val container =
                AppContainer(
                    database = openPrefsDatabase(dir, SystemFileSystem) { name -> Room.databaseBuilder<PrefsDatabase>(name = name) },
                    warlockDirs = WarlockDirs(dir.toString(), Path(dir, "data").toString(), dir.toString(), dir.toString()),
                    fileSystem = SystemFileSystem,
                    soundPlayer =
                        object : SoundPlayer {
                            override suspend fun playSound(filename: String): String? = null
                        },
                    warlockProxyFactory = { throw UnsupportedOperationException() },
                    crashReporting =
                        CrashReporting(
                            dir.toString(),
                            Path(dir, "data").toString(),
                            SystemFileSystem,
                            object : CrashReporter {
                                override fun start(onReport: (eventId: String, json: String) -> Unit) = Unit

                                override fun stop() = Unit
                            },
                        ),
                )
            try {
                var socketClosed = false
                val socket =
                    object : WarlockSocket {
                        override val isClosed get() = socketClosed

                        override suspend fun connect(
                            host: String,
                            port: Int,
                        ) = Unit

                        override suspend fun readLine(): String? = null

                        override suspend fun readAvailable(min: Int): String? = null

                        override fun ready() = true

                        override suspend fun write(text: String) = Unit

                        override fun close() = run { socketClosed = true }
                    }
                val registry = container.windowRegistryFactory.create()
                val client = container.warlockClientFactory.createClient(registry, socket)
                val tab = GameState()
                val groups =
                    object : ArrayList<GameWindowGroup>() {
                        override fun remove(element: GameWindowGroup) =
                            super.remove(element).also { assertTrue(socketClosed, "cleanup finished before removal") }
                    }
                groups += GameWindowGroup(1, tab)
                val started = CompletableDeferred<Unit>()
                val release = CompletableDeferred<Unit>()
                val login = launch { container.gameViewModelFactory.connect(GatedClient(client, started, release), "key", registry, tab) }
                started.await()
                val closing = CompletableDeferred<Unit>()
                val closer = WindowGroupCloser(groups, Any(), {}, {})
                val close =
                    launch {
                        closer.closeTab(tab) {
                            closing.complete(Unit)
                            login.cancelAndJoin()
                        }
                    }
                closing.await()
                assertFalse(close.isCompleted) // the handoff has not been released
                release.complete(Unit)
                close.join()
                assertTrue(socketClosed && groups.isEmpty())
            } finally {
                Dispatchers.resetMain()
                container.database.close()
            }
        }
}
