package warlockfe.warlock3.app

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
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
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.runComposeUiTest
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.compose.LocalViewModelStoreOwner
import androidx.lifecycle.viewmodel.compose.rememberViewModelStoreOwner
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.room3.Room
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import kotlinx.io.files.Path
import kotlinx.io.files.SystemFileSystem
import warlockfe.warlock3.compose.AppContainer
import warlockfe.warlock3.compose.MainScreen
import warlockfe.warlock3.compose.crash.CrashReporter
import warlockfe.warlock3.compose.crash.CrashReporting
import warlockfe.warlock3.compose.desktop.shim.WarlockDialog
import warlockfe.warlock3.compose.desktop.ui.game.DesktopDockHost
import warlockfe.warlock3.compose.desktop.ui.game.LocalDesktopDockHost
import warlockfe.warlock3.compose.model.GameScreen
import warlockfe.warlock3.compose.model.GameState
import warlockfe.warlock3.compose.openPrefsDatabase
import warlockfe.warlock3.compose.ui.sge.SgeViewModel
import warlockfe.warlock3.compose.ui.sge.SgeViewModelFactory
import warlockfe.warlock3.core.client.WarlockClient
import warlockfe.warlock3.core.prefs.PrefsDatabase
import warlockfe.warlock3.core.prefs.repositories.MainWindowBounds
import warlockfe.warlock3.core.sge.AutoConnectResult
import warlockfe.warlock3.core.sge.SgeClient
import warlockfe.warlock3.core.sge.SgeClientFactory
import warlockfe.warlock3.core.sge.SgeEvent
import warlockfe.warlock3.core.sge.SgeSettings
import warlockfe.warlock3.core.sge.StoredConnection
import warlockfe.warlock3.core.util.SoundPlayer
import warlockfe.warlock3.core.util.WarlockDirs
import warlockfe.warlock3.wrayth.network.NetworkSocket
import java.awt.EventQueue
import java.nio.file.Files
import kotlin.coroutines.CoroutineContext
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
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
    fun `a switch keeps the inactive tab and defers its dialog and dock host`() =
        runComposeUiTest {
            val (group, tabs) = twoTabs()
            val (first, second) = tabs
            val active = mutableStateOf(first)
            val requestedBy = mutableStateOf<GameState?>(null)
            val entries = mutableMapOf<GameState, TextFieldState>()
            val models = mutableMapOf<GameState, TrackingViewModel>()
            val dockHosts = mutableMapOf<GameState, DesktopDockHost?>()
            var openedFor: GameState? = null
            setContent {
                TrackTabDestinations(group)
                TabbedContent(active.value, group::viewModelStoreOwner, group::dockHost) { tab ->
                    dockHosts[tab] = LocalDesktopDockHost.current
                    CompositionLocalProvider(LocalViewModelStoreOwner provides rememberViewModelStoreOwner(group.navigationProvider(tab))) {
                        models[tab] =
                            viewModel { TrackingViewModel() }
                    }
                    if (requestedBy.value === tab) {
                        WarlockDialog(
                            title = "Request",
                            onCloseRequest = {},
                            host = { content ->
                                openedFor = tab
                                DisposableEffect(tab) { onDispose { if (openedFor === tab) openedFor = null } }
                                content()
                            },
                        ) { Box(Modifier.testTag("dialog")) }
                    }
                    val requester = remember { FocusRequester() }
                    BasicTextField(
                        state = entries.getOrPut(tab) { TextFieldState() },
                        modifier = Modifier.testTag(if (tab === first) "first" else "second").focusRequester(requester),
                    )
                    LaunchedEffect(tab) { requester.requestFocus() }
                }
            }
            waitForIdle()
            onNodeWithTag("first").assertIsFocused()
            onNodeWithTag("first").performTextInput("look")
            assertEquals("look", entries.getValue(first).text.toString())
            val firstModel = models.getValue(first)
            requestedBy.value = second // its dialog must wait while the tab is in the background
            waitForIdle()
            assertNull(openedFor)
            onNodeWithTag("dialog").assertDoesNotExist()
            active.value = second
            waitForIdle()
            assertSame(second, openedFor)
            onNodeWithTag("dialog").assertExists()
            assertSame(group.dockHost(first), dockHosts[first]) // the inactive tab keeps its dock host
            assertFalse(firstModel.cleared)
            onNodeWithTag("second").performTextInput("wave")
            assertEquals("wave", entries.getValue(second).text.toString())
            active.value = first
            waitForIdle()
            assertNull(openedFor)
            assertSame(firstModel, models[first])
            onNodeWithTag("first").performTextInput(" again")
            assertEquals("look again", entries.getValue(first).text.toString())
            group.closeTab(first)
            waitForIdle()
            assertTrue(firstModel.cleared)
        }

    @Test
    fun `switching to a closing tab does not recreate its store`() =
        runComposeUiTest {
            val (group, tabs) = twoTabs()
            val active = mutableStateOf(tabs[0])
            val models = mutableMapOf<GameState, TrackingViewModel>()
            var created = 0
            setContent {
                TabbedContent(active.value, group::viewModelStoreOwner) { tab ->
                    models[tab] = viewModel { TrackingViewModel().also { created++ } }
                }
            }
            waitForIdle()
            active.value = tabs[1] // compose the second tab once, so it has a store to clear
            waitForIdle()
            active.value = tabs[0]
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

    /**
     * The wizard's store is the one the production navigation decorator creates, not a key this
     * test guesses: the wizard is drawn by [MainScreen], the tab is then switched away, the login
     * finishes in the background, and only then does the dashboard come back and open a new wizard.
     */
    @Test
    fun `a wizard finished while its tab was in the background is not revived by the dashboard`() =
        androidx.compose.ui.test.v2.runComposeUiTest {
            Dispatchers.setMain(Edt) // lifecycle-aware navigation checks its host thread
            val dir = Files.createTempDirectory("warlock-wizard-tab")
            val database = openPrefsDatabase(Path(dir.toString()), SystemFileSystem) { Room.databaseBuilder<PrefsDatabase>(name = it) }
            try {
                val container = appContainer(database, Dispatchers.Default)
                val registry = container.windowRegistryFactory.create()
                val client =
                    ConnectedClient(
                        container.warlockClientFactory.createClient(registry, NetworkSocket(Dispatchers.Default)),
                    )
                val settings = SgeSettings("localhost", 1, ByteArray(0), secure = true)
                val sgeFactory =
                    SgeViewModelFactory(
                        clientSettingRepository = container.clientSettings,
                        accountRepository = container.accountRepository,
                        connectionRepository = container.connectionRepository,
                        warlockClientFactory = container.warlockClientFactory,
                        sgeClientFactory =
                            object : SgeClientFactory {
                                override fun create(): SgeClient = OfflineSgeClient()
                            },
                        gameViewModelFactory = container.gameViewModelFactory,
                        windowRegistryFactory = container.windowRegistryFactory,
                        ioDispatcher = Dispatchers.Unconfined,
                        selectorManager = container.selectorManager,
                    )
                val tab = GameState()
                val other = GameState()
                val group = GameWindowGroup(1, tab).apply { addTab(other, select = false) }
                val active = mutableStateOf(tab)
                val login = mutableStateOf(false)
                val screen = mutableStateOf<GameScreen?>(null)
                val wizards = mutableListOf<SgeViewModel>()
                var openWizard: (() -> Unit)? = null
                setContent {
                    TrackTabDestinations(group)
                    // A login belongs to the tab, not to whatever UI it happens to have on screen.
                    if (login.value) {
                        LaunchedEffect(Unit) { container.gameViewModelFactory.connect(client, "key", registry, tab) }
                    }
                    LaunchedEffect(screen.value) { screen.value?.let { tab.setScreen(it) } }
                    if (active.value === tab) {
                        MainScreen(
                            sgeViewModelFactory = sgeFactory,
                            dashboardViewModelFactory = container.dashboardViewModelFactory,
                            gameState = tab,
                            updateCurrentCharacter = {},
                            sgeSettings = settings,
                            dashboardContent = { _, connectToSge -> openWizard = connectToSge },
                            wizardContent = { viewModel, _ -> if (wizards.lastOrNull() !== viewModel) wizards += viewModel },
                            gameContent = { _, _ -> },
                            errorContent = { _, _ -> },
                            viewModelStoreProvider = group.navigationProvider(tab),
                        )
                    }
                }
                waitForIdle()
                assertNotNull(openWizard)
                openWizard.invoke()
                waitForIdle()
                assertEquals(1, wizards.size)
                val wizard = wizards.single()

                active.value = other // the tab's navigation host leaves composition
                waitForIdle()
                login.value = true // and the login finishes while it is in the background
                waitForIdle()
                val loggedIn = assertIs<GameScreen.ConnectedGameState>(tab.screen).viewModel
                screen.value = GameScreen.Dashboard // back to the dashboard, still unmounted
                waitForIdle()

                active.value = tab
                waitForIdle()
                openWizard.invoke()
                waitForIdle()
                assertEquals(2, wizards.size)
                assertNotSame(wizard, wizards.last()) // the finished wizard's store was cleared
                loggedIn.close()
            } finally {
                database.close()
                dir.toFile().deleteRecursively()
            }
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

    /** The desktop UI thread, which lifecycle-aware navigation checks its changes against. */
    private object Edt : CoroutineDispatcher() {
        override fun isDispatchNeeded(context: CoroutineContext): Boolean = !EventQueue.isDispatchThread()

        override fun dispatch(
            context: CoroutineContext,
            block: Runnable,
        ) = EventQueue.invokeLater(block)
    }

    /** A real client whose connect returns at once, so a tab is connected without opening a socket. */
    private class ConnectedClient(
        delegate: WarlockClient,
    ) : WarlockClient by delegate {
        override suspend fun connect(key: String) = Unit
    }

    /** A connected client whose parting quit suspends, so a real close can be held open. */
    private class QuitGatedClient(
        delegate: WarlockClient,
    ) : WarlockClient by delegate {
        val quitting = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()

        override suspend fun connect(key: String) = Unit

        override suspend fun sendCommandDirect(command: String) {
            quitting.complete(Unit)
            release.await()
        }
    }

    /** An SGE server that is not reachable, so the wizard stays put instead of opening a game. */
    private class OfflineSgeClient : SgeClient {
        override val eventFlow = MutableSharedFlow<SgeEvent>()

        override suspend fun connect(settings: SgeSettings) = false

        override suspend fun login(
            username: String,
            password: String,
        ) = Unit

        override suspend fun requestGameList() = Unit

        override suspend fun requestCharacterList() = Unit

        override suspend fun selectGame(gameCode: String) = Unit

        override suspend fun selectCharacter(characterCode: String) = Unit

        override suspend fun autoConnect(
            settings: SgeSettings,
            connection: StoredConnection,
        ): AutoConnectResult = AutoConnectResult.Failure("offline")

        override fun close() = Unit
    }

    // The Dashboard action is group-scoped: it must finish after the tab's UI unmounts mid-close.
    @Test
    fun `a tab switch while the dashboard close is suspended still leaves the game`() =
        androidx.compose.ui.test.v2.runComposeUiTest {
            Dispatchers.setMain(Edt)
            val dir = Files.createTempDirectory("warlock-tab-dashboard")
            val database = openPrefsDatabase(Path(dir.toString()), SystemFileSystem) { Room.databaseBuilder<PrefsDatabase>(name = it) }
            try {
                val container = appContainer(database, Dispatchers.Default)
                val registry = container.windowRegistryFactory.create()
                val client = QuitGatedClient(container.warlockClientFactory.createClient(registry, NetworkSocket(Dispatchers.Default)))
                val tab = GameState()
                val group = GameWindowGroup(1, tab).apply { addTab(GameState(), select = false) }
                val scope = CoroutineScope(SupervisorJob() + Edt)
                val actions = WindowGroupActions(mutableListOf(group), Any(), scope, {}, {})
                setContent {
                    LaunchedEffect(Unit) { container.gameViewModelFactory.connect(client, "key", registry, tab) }
                    if (group.activeTab === tab) {
                        Box(Modifier.fillMaxSize().testTag("dashboard").clickable { actions.goToDashboard(tab) })
                    }
                }
                waitUntil(timeoutMillis = 5_000) { tab.screen is GameScreen.ConnectedGameState }
                onNodeWithTag("dashboard").performClick()
                waitUntil(timeoutMillis = 5_000) { client.quitting.isCompleted }
                group.selectTab(group.tabs.last()) // the tab's UI leaves composition while close is suspended
                waitForIdle()
                onNodeWithTag("dashboard").assertDoesNotExist()
                assertFalse(client.disconnected.value)
                client.release.complete(Unit)
                waitUntil(timeoutMillis = 5_000) { tab.screen === GameScreen.Dashboard && client.disconnected.value }
                scope.cancel()
            } finally {
                database.close()
                dir.toFile().deleteRecursively()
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
}
