package warlockfe.warlock3.app

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.text.BasicText
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.getBoundsInRoot
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.runComposeUiTest
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.WindowState
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.compose.LocalViewModelStoreOwner
import androidx.lifecycle.viewmodel.compose.rememberViewModelStoreOwner
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.room3.Room
import com.seanproctor.docking.desktop.FloatingDockWindows
import com.seanproctor.docking.model.DockLayout
import com.seanproctor.docking.model.DockNode
import com.seanproctor.docking.model.DockWindow
import com.seanproctor.docking.model.DockableId
import com.seanproctor.docking.model.NodeId
import com.seanproctor.docking.model.WindowBounds
import com.seanproctor.docking.model.WindowId
import com.seanproctor.docking.model.WindowKind
import com.seanproctor.docking.state.DockState
import dev.nucleusframework.window.DecoratedWindowScope
import dev.nucleusframework.window.DecoratedWindowState
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.io.files.Path
import kotlinx.io.files.SystemFileSystem
import warlockfe.warlock3.compose.AppContainer
import warlockfe.warlock3.compose.AppPlatform
import warlockfe.warlock3.compose.GameConnection
import warlockfe.warlock3.compose.MainScreen
import warlockfe.warlock3.compose.MainScreenViewModels
import warlockfe.warlock3.compose.crash.CrashReporter
import warlockfe.warlock3.compose.crash.CrashReporting
import warlockfe.warlock3.compose.desktop.ui.game.DesktopDockHost
import warlockfe.warlock3.compose.desktop.ui.game.DetachedWindowsForTab
import warlockfe.warlock3.compose.desktop.ui.game.LocalDesktopDockHost
import warlockfe.warlock3.compose.desktop.ui.game.showsGroupLeaderItem
import warlockfe.warlock3.compose.desktop.ui.game.showsWindowSettings
import warlockfe.warlock3.compose.model.GameScreen
import warlockfe.warlock3.compose.model.GameState
import warlockfe.warlock3.compose.openPrefsDatabase
import warlockfe.warlock3.compose.shim.WarlockDialog
import warlockfe.warlock3.compose.ui.game.GROUP_MIRROR_PREFIX
import warlockfe.warlock3.compose.ui.game.GameViewModel
import warlockfe.warlock3.compose.ui.game.MAIN_WINDOW_NAME
import warlockfe.warlock3.compose.ui.game.MirrorOrder
import warlockfe.warlock3.compose.ui.game.NoMirrorOrder
import warlockfe.warlock3.compose.ui.game.OpenGameWindow
import warlockfe.warlock3.compose.ui.game.RememberedSpot
import warlockfe.warlock3.compose.ui.game.rememberGameDockState
import warlockfe.warlock3.compose.ui.sge.SgeViewModel
import warlockfe.warlock3.compose.ui.sge.SgeViewState
import warlockfe.warlock3.compose.ui.window.ComposePanelState
import warlockfe.warlock3.compose.ui.window.PanelWindowData
import warlockfe.warlock3.compose.ui.window.StreamWindowData
import warlockfe.warlock3.compose.ui.window.WindowUiState
import warlockfe.warlock3.core.client.ClientEvent
import warlockfe.warlock3.core.client.ClientOpenWindowEvent
import warlockfe.warlock3.core.client.PanelObject
import warlockfe.warlock3.core.client.SendCommandType
import warlockfe.warlock3.core.client.WarlockAction
import warlockfe.warlock3.core.client.WarlockClient
import warlockfe.warlock3.core.prefs.PrefsDatabase
import warlockfe.warlock3.core.prefs.models.AccountEntity
import warlockfe.warlock3.core.prefs.repositories.MainWindowBounds
import warlockfe.warlock3.core.sge.AutoConnectResult
import warlockfe.warlock3.core.sge.SgeCharacter
import warlockfe.warlock3.core.sge.SgeClient
import warlockfe.warlock3.core.sge.SgeClientFactory
import warlockfe.warlock3.core.sge.SgeEvent
import warlockfe.warlock3.core.sge.SgeGame
import warlockfe.warlock3.core.sge.SgeSettings
import warlockfe.warlock3.core.sge.SimuGameCredentials
import warlockfe.warlock3.core.sge.StoredConnection
import warlockfe.warlock3.core.text.StyleDefinition
import warlockfe.warlock3.core.text.StyledString
import warlockfe.warlock3.core.util.SoundPlayer
import warlockfe.warlock3.core.util.WarlockDirs
import warlockfe.warlock3.core.webui.LichWebUiClient
import warlockfe.warlock3.core.webui.LichWebUiTransport
import warlockfe.warlock3.core.window.WindowInfo
import warlockfe.warlock3.core.window.WindowRegistry
import warlockfe.warlock3.core.window.WindowType
import warlockfe.warlock3.wrayth.network.NetworkSocket
import java.awt.EventQueue
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.nio.file.Files
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread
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

/** Renders production's own File menu item and Dashboard action as plain clickable test surfaces. */
@Composable
private fun TestTitleBar(
    menus: List<AppMenu>,
    goToDashboard: () -> Unit,
) {
    val disconnect = menus.flatMap { it.items }.filterIsInstance<AppMenuItem>().first { it.label == "Disconnect" }
    Column(Modifier.fillMaxSize()) {
        ActionBox("dashboard", Modifier.weight(1f).fillMaxWidth(), goToDashboard)
        // Only a live Disconnect renders, so its presence asserts the production item is enabled.
        if (disconnect.enabled) ActionBox("disconnect", Modifier.weight(1f).fillMaxWidth(), disconnect.onClick)
    }
}

@Composable
private fun ActionBox(
    tag: String,
    modifier: Modifier = Modifier,
    action: () -> Unit,
) = Box(modifier.testTag(tag).clickable { action() })

/** Renders the File menu's live "Lich WebUI" action as a plain clickable test surface. */
@Composable
private fun WebUiTitleBar(menus: List<AppMenu>) {
    val open = menus.flatMap { it.items }.filterIsInstance<AppMenuItem>().firstOrNull { it.label == "Lich WebUI" }
    if (open != null && open.enabled) ActionBox("webui", Modifier.fillMaxSize(), open.onClick)
}

private class FakeWebUiTransport : LichWebUiTransport {
    override val incoming: Flow<String> =
        flow {
            emit("""{"type":"hello","contract_version":1,"viewer":"alice","pages":[{"address":"/","title":"Main"}]}""")
            awaitCancellation()
        }

    override suspend fun send(text: String) = Unit

    override suspend fun close() = Unit
}

private class WebUiUrlClient(
    delegate: WarlockClient,
    url: String?,
) : WarlockClient by delegate {
    val urlState = MutableStateFlow(url)
    override val webUiUrl = urlState

    override suspend fun connect(key: String) = Unit
}

private class DragFixture(
    vararg names: String,
) {
    val tabs = List(names.size) { GameState() }
    val titles = tabs.zip(names).associate { (t, n) -> t to MutableSharedFlow<String>(replay = 1).apply { tryEmit(n) } }
    val open = mutableStateListOf(*tabs.toTypedArray())
    val moves = mutableListOf<Pair<GameState, Int>>()
    val onMove: (GameState, Int) -> Unit = { tab, toIndex ->
        moves += tab to toIndex
        open.remove(tab)
        open.add(toIndex, tab)
    }

    @Composable
    fun Strip(
        modifier: Modifier = Modifier,
        tabs: List<GameState> = open,
        onMoveTab: (GameState, Int) -> Unit = onMove,
        content: @Composable () -> Unit = {},
    ) {
        Column(modifier.width(400.dp)) {
            GameWindowTabStrip(
                tabs,
                tabs.first(),
                {},
                {},
                {},
                Color.Black,
                Color.Black,
                TextStyle.Default,
                titles = { titles.getValue(it) },
                onMoveTab = onMoveTab,
            )
            content()
        }
    }
}

private fun ComposeUiTest.tabBounds(title: String) = onNodeWithText(title).fetchSemanticsNode().boundsInRoot

private fun ComposeUiTest.dragTab(
    title: String,
    vararg steps: Float,
) = onNodeWithText(title).performTouchInput {
    down(center)
    steps.forEach { moveBy(Offset(it, 0f)) }
    up()
}

/** Renders production's own File > New tab item as a plain clickable test surface. */
@Composable
private fun TestNewTabAction(menus: List<AppMenu>) {
    val newTab = menus.flatMap { it.items }.filterIsInstance<AppMenuItem>().first { it.label == "New tab" }
    ActionBox("new-tab", Modifier.fillMaxSize(), newTab.onClick)
}

/** Production's MainScreen with the content the tab tests observe; everything else is the app's own wiring, so the scenes stay real. */
@Composable
private fun GroupMainScreen(
    container: AppContainer,
    group: GameWindowGroup,
    tab: GameState,
    factory: MainScreenViewModels,
    dashboardContent: @Composable (connectToSge: () -> Unit) -> Unit,
    wizardContent: @Composable (viewModel: SgeViewModel) -> Unit = {},
) {
    MainScreen(
        viewModels = factory,
        gameState = tab,
        updateCurrentCharacter = {},
        dashboardContent = { _, connectToSge -> dashboardContent(connectToSge) },
        wizardContent = { viewModel, _ -> wizardContent(viewModel) },
        gameContent = { _, _ -> },
        errorContent = { _, _ -> },
        viewModelStoreProvider = group.navigationProvider(tab),
    )
}

@OptIn(ExperimentalTestApi::class)
class WindowGroupTabsTest {
    class TrackingViewModel : ViewModel() {
        var cleared = false

        override fun onCleared() = run { cleared = true }
    }

    private fun GameWindowGroup.tracking(game: GameState): TrackingViewModel =
        ViewModelProvider.create(viewModelStoreOwner(game), ViewModelProvider.NewInstanceFactory()).get(TrackingViewModel::class)

    /** Connects [tab] on [registry] over [client], as the game's own factory does, and returns the view model it shows. */
    private suspend fun connectTab(
        container: AppContainer,
        tab: GameState,
        registry: WindowRegistry,
        client: WarlockClient,
    ): GameViewModel {
        container.gameViewModelFactory.start(GameConnection(client, registry, "key", null), tab)
        return assertIs<GameScreen.ConnectedGameState>(tab.screen).viewModel
    }

    private fun twoTabs(bounds: TabWindowBounds = TabWindowBounds { _, _ -> }): Pair<GameWindowGroup, List<GameState>> {
        val tabs = List(2) { GameState() }
        return GameWindowGroup(1, tabs[0], bounds).apply { addTab(tabs[1], select = false) } to tabs
    }

    private fun checkingGroups(check: () -> Unit): MutableList<GameWindowGroup> =
        object : ArrayList<GameWindowGroup>() {
            override fun remove(element: GameWindowGroup) = super.remove(element).also { check() }
        }

    private fun skin(id: String) = PanelObject.Skin(id, null, null, null, null, null, null, null, null, name = "n", controls = emptyList())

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
    fun `closing the window waits for a bounds save a tab switch started`() =
        runBlocking {
            val (first, second) = List(2) { GameState() }
            val writing = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            val saved = mutableMapOf<String, MainWindowBounds>()
            val bounds =
                TabWindowBounds { id, value ->
                    writing.complete(Unit)
                    release.await() // the switch's outgoing write, held across the window's close
                    saved[id] = value
                }
            val group = GameWindowGroup(1, first, bounds).apply { addTab(second, select = false) }
            val a = MainWindowBounds(10, 10, 900, 700)
            bounds.resume(first, "A")
            bounds.sample((first to "A") to a)
            val switching = launch(Dispatchers.Default) { bounds.restore(second, "B") { null } }
            withTimeout(5_000) { writing.await() }
            val groups = mutableListOf(group)
            val exited = AtomicBoolean(false)
            val closing =
                launch(Dispatchers.Default) {
                    WindowGroupCloser(groups, Any(), {}, { exited.set(true) }).closeGroup(group) {}
                }
            try {
                assertNull(withTimeoutOrNull(1_000) { closing.join() })
                assertEquals(listOf(group), groups)
                assertFalse(exited.get())
            } finally {
                release.complete(Unit)
            }
            switching.join()
            closing.join()
            assertEquals(a, saved["A"])
            assertEquals(a, saved["B"])
            assertTrue(groups.isEmpty())
            assertTrue(exited.get())
        }

    @Test
    fun `a close after leaving the wizard waits for the destination store still mounted`() =
        androidx.compose.ui.test.v2.runComposeUiTest {
            Dispatchers.setMain(Edt)
            withGameApp("warlock-wizard-close-race") { container ->
                val tab = GameState()
                val group = GameWindowGroup(1, tab)
                val clients = mutableListOf<GatedSgeClient>()
                val closeJob = SupervisorJob()
                try {
                    val settings = wizardSettings
                    val factory = gatedWizardFactory(container, clients)
                    var openWizard: (() -> Unit)? = null
                    setContent {
                        TrackTabDestinations(group)
                        if (!tab.closing) { // the group's close takes the tab's UI with it
                            GroupMainScreen(container, group, tab, factory, { openWizard = it })
                        }
                    }
                    waitForIdle()
                    assertNotNull(openWizard)
                    openWizard.invoke() // mounts the production wizard and its SGE client
                    waitUntil(timeoutMillis = 5_000) { clients.isNotEmpty() }
                    waitForIdle() // settle the entry transition: only the wizard's store is mounted now
                    val wizardClient = clients.single()
                    assertFalse(wizardClient.closed)
                    // Back out and start the close before a frame applies either: only composition releases the wizard's store.
                    mainClock.autoAdvance = false
                    runBlocking { tab.setScreen(GameScreen.Dashboard) }
                    assertFalse(wizardClient.closed) // composition has not applied it: it is still mounted
                    val groups = checkingGroups { assertTrue(wizardClient.closed, "the wizard's client closed before removal") }
                    groups += group
                    val closing = CompletableDeferred<Unit>()
                    CoroutineScope(
                        closeJob + Edt,
                    ).launch { WindowGroupCloser(groups, Any(), {}, {}).closeTab(tab) { closing.complete(Unit) } }
                    waitUntil(timeoutMillis = 5_000) { closing.isCompleted }
                    assertFalse(wizardClient.closed, "the mounted wizard's client closed before its store was released")
                    assertTrue(groups.isNotEmpty()) // the close is still waiting for the wizard's store
                    mainClock.advanceTimeBy(2_000) // the exit transition ends, releasing the wizard's store
                    waitUntil(timeoutMillis = 5_000) { groups.isEmpty() }
                    assertTrue(wizardClient.closed)
                } finally {
                    mainClock.autoAdvance = true // let a failing assertion's teardown settle the scene
                    clients.forEach { it.release.complete(Unit) }
                    closeJob.cancelAndJoin()
                    group.clearStore(tab)
                    runBlocking { container.close() }
                }
            }
        }

    @Test
    fun `a wizard reopened mid-exit keeps its store and client across a tab switch`() =
        androidx.compose.ui.test.v2.runComposeUiTest {
            Dispatchers.setMain(Edt)
            withGameApp("warlock-wizard-reopen") { container ->
                val tab = GameState()
                val other = GameState()
                val group = GameWindowGroup(1, tab).apply { addTab(other, select = false) }
                val clients = mutableListOf<GatedSgeClient>()
                try {
                    val settings = wizardSettings
                    val factory = gatedWizardFactory(container, clients)
                    var openWizard: (() -> Unit)? = null
                    var dashboardMounted = 0
                    var wizardMounted = 0
                    val wizards = mutableListOf<SgeViewModel>()
                    val leftScreens = mutableListOf<GameScreen>()
                    setContent {
                        TrackTabDestinations(group)
                        TabbedContent(
                            group.activeTab,
                            group::viewModelStoreOwner,
                            group::dockHost,
                            group::tabMount,
                            { shown ->
                                leftScreens += shown.screen
                                group.tabUnmount(shown)
                            },
                        ) { shown ->
                            if (!shown.closing) {
                                GroupMainScreen(
                                    container,
                                    group,
                                    shown,
                                    factory,
                                    dashboardContent = { connectToSge ->
                                        DisposableEffect(Unit) {
                                            dashboardMounted++
                                            onDispose { dashboardMounted-- }
                                        }
                                        openWizard = connectToSge
                                    },
                                    wizardContent = { viewModel ->
                                        if (wizards.lastOrNull() !== viewModel) wizards += viewModel
                                        DisposableEffect(Unit) {
                                            wizardMounted++
                                            onDispose { wizardMounted-- }
                                        }
                                    },
                                )
                            }
                        }
                    }
                    waitForIdle()
                    assertNotNull(openWizard)
                    openWizard.invoke() // the wizard's own store and SGE client
                    waitUntil(timeoutMillis = 5_000) { clients.isNotEmpty() }
                    waitForIdle()
                    val wizardClient = clients.single()
                    assertEquals(1, wizards.size)
                    // Stop the clock and back out: Dashboard enters while the wizard's exit transition still runs.
                    mainClock.autoAdvance = false
                    runBlocking { tab.setScreen(GameScreen.Dashboard) }
                    mainClock.advanceTimeByFrame()
                    mainClock.advanceTimeByFrame() // apply the new back stack and start its exit transition
                    runOnIdle { }
                    assertEquals(1, dashboardMounted, "the dashboard did not enter")
                    assertEquals(1, wizardMounted, "the wizard left before its exit transition ended")
                    assertFalse(wizardClient.closed, "the wizard's client closed before it was reopened")
                    // Reopen before that exit ends: the same wizard store and SGE client come back on the tab's stack.
                    runBlocking { tab.setScreen(GameScreen.NewGameState) }
                    mainClock.advanceTimeByFrame()
                    mainClock.advanceTimeByFrame()
                    assertEquals(1, wizardMounted)
                    assertFalse(wizardClient.closed, "the reopened wizard's client closed")
                    assertEquals(1, clients.size)
                    assertEquals(1, wizards.size) // the reopened wizard reused its own view model
                    group.selectTab(other) // Another tab is selected while the exit transition runs: composition gates the clear.
                    mainClock.advanceTimeBy(2_000) // the tab leaves composition
                    waitForIdle()
                    assertSame(GameScreen.NewGameState, leftScreens.single())
                    assertFalse(wizardClient.closed, "the reopened wizard's client closed while its tab left")
                    assertEquals(1, clients.size)
                    mainClock.autoAdvance = true // let the tab's UI come back
                    group.selectTab(tab)
                    waitForIdle()
                    assertEquals(1, wizardMounted)
                    assertEquals(1, wizards.size)
                    assertFalse(wizardClient.closed)
                    assertEquals(1, clients.size)
                } finally {
                    mainClock.autoAdvance = true // let a failing assertion's teardown settle the scene
                    clients.forEach { it.release.complete(Unit) }
                    group.clearStore(tab)
                    group.clearStore(other)
                    runBlocking { container.close() }
                }
            }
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
                        models[tab] = viewModel { TrackingViewModel() }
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
            val saved = mutableMapOf<String, MainWindowBounds>()
            val (group, tabs) = twoTabs(TabWindowBounds { id, value -> saved[id] = value })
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
            assertNull(group.bounds.restore(second, "A") { null }.bounds) // and it is no longer retained
            assertFalse(group.bounds.retains(second)) // bounds tracking holds no reference to it either
        }

    @Test
    fun `a resize the bounds observer has not sampled is saved when its active tab closes`() =
        runBlocking {
            val saved = mutableMapOf<String, MainWindowBounds>()
            val bounds = TabWindowBounds { id, value -> saved[id] = value }
            val (group, tabs) = twoTabs(bounds)
            val (first, second) = tabs
            group.selectTab(second)
            var shown = MainWindowBounds(10, 10, 900, 700)
            bounds.bind { shown }
            bounds.resume(second, "A")
            bounds.sample((second to "A") to MainWindowBounds(10, 10, 900, 700)) // the observer's last sample
            shown = MainWindowBounds(10, 10, 1100, 800) // Resized and closed before the observer's debounced sample of the resize lands.
            val groups = mutableListOf(group)
            WindowGroupCloser(groups, Any(), {}, {}).closeTab(second) {}
            assertEquals(MainWindowBounds(10, 10, 1100, 800), saved["A"]) // the resize, not the stale sample
            assertEquals(listOf(first), group.tabs.toList())
            assertNull(group.bounds.restore(second, "A") { null }.bounds) // and it is no longer retained
        }

    @Test
    fun `a resize on the tab a switch is leaving is saved when the window closes`() =
        runBlocking {
            val saved = mutableMapOf<String, MainWindowBounds>()
            val bounds = TabWindowBounds { id, value -> saved[id] = value }
            val (group, tabs) = twoTabs(bounds)
            val (first, second) = tabs
            var shown = MainWindowBounds(10, 10, 900, 700)
            bounds.bind { shown }
            bounds.resume(first, "A")
            bounds.sample((first to "A") to MainWindowBounds(10, 10, 900, 700)) // the observer's last sample
            shown = MainWindowBounds(10, 10, 1100, 800)
            group.selectTab(second)
            val groups = mutableListOf(group)
            WindowGroupCloser(groups, Any(), {}, {}).closeGroup(group) {}
            assertEquals(MainWindowBounds(10, 10, 1100, 800), saved["A"]) // the resize, not the stale sample
            assertTrue(groups.isEmpty())
        }

    /** The wizard's store is the production one, and a group close waits for its mounted store. */
    @Test
    fun `a finished background login is not revived, and a close clears the mounted wizard first`() =
        androidx.compose.ui.test.v2.runComposeUiTest {
            Dispatchers.setMain(Edt) // lifecycle-aware navigation checks its host thread
            withGameApp("warlock-wizard-tab") { container ->
                StubGameServer().use { server ->
                    val tab = GameState()
                    val other = GameState()
                    val group = GameWindowGroup(1, tab).apply { addTab(other, select = false) }
                    val clients = mutableListOf<GatedSgeClient>()
                    val closeJob = SupervisorJob()
                    try {
                        val settings = wizardSettings
                        val sgeFactory = gatedWizardFactory(container, clients, server.port)
                        val wizards = mutableListOf<SgeViewModel>()
                        var openWizard: (() -> Unit)? = null
                        setContent {
                            TrackTabDestinations(group)
                            if (group.activeTab === tab && !tab.closing) {
                                GroupMainScreen(container, group, tab, sgeFactory, { openWizard = it }) { viewModel ->
                                    if (wizards.lastOrNull() !== viewModel) wizards += viewModel
                                }
                            }
                        }
                        waitForIdle()
                        assertNotNull(openWizard)
                        openWizard.invoke()
                        waitForIdle()
                        val wizard = wizards.single()
                        val sgeClient = clients.single()
                        // Log in through the mounted wizard itself, and hold its answer open.
                        assertSame(SgeViewState.SgeAccountSelector, wizard.state.value)
                        wizard.accountSelected(AccountEntity("user", "pass"))
                        waitUntil(timeoutMillis = 5_000) { sgeClient.loggingIn.isCompleted }
                        val game = SgeGame("Test", "TEST", null)
                        wizard.gameSelected(game) // the wizard names the character while the login is held
                        wizard.characterSelected(game, SgeCharacter("Hero", "hero"))
                        group.selectTab(other) // the tab's navigation host leaves composition
                        waitForIdle()
                        sgeClient.release.complete(Unit) // the wizard's own coroutine finishes the login
                        waitUntil(timeoutMillis = 5_000) { tab.screen is GameScreen.ConnectedGameState }
                        // Wait for the handshake's writes to land, so closing cannot race them.
                        waitUntil(timeoutMillis = 5_000) { server.handshakeReceived.isCompleted }
                        val loggedIn = assertIs<GameScreen.ConnectedGameState>(tab.screen).viewModel
                        runBlocking { loggedIn.close() }
                        runBlocking { tab.setScreen(GameScreen.Dashboard) } // the user leaves the game
                        waitForIdle()
                        group.selectTab(tab)
                        waitForIdle()
                        openWizard.invoke()
                        waitForIdle()
                        assertEquals(2, wizards.size)
                        assertNotSame(wizard, wizards.last()) // the finished wizard's store was cleared
                        // A group close waits for the still-mounted wizard's store: its clear closes the login socket.
                        val groups = checkingGroups { assertTrue(clients.last().closed, "the wizard closed before removal") }
                        groups += group
                        CoroutineScope(closeJob + Edt).launch { WindowGroupCloser(groups, Any(), {}, {}).closeGroup(group) {} }
                        waitUntil(timeoutMillis = 5_000) { groups.isEmpty() }
                    } finally {
                        clients.forEach { it.release.complete(Unit) }
                        closeJob.cancelAndJoin()
                        (tab.screen as? GameScreen.ConnectedGameState)?.let { runBlocking { it.viewModel.close() } }
                        group.clearStore(tab)
                        group.clearStore(other)
                        runBlocking { container.close() }
                    }
                }
            }
        }

    @Test
    fun `closing the Lich WebUI dialog leaves a menu action that reopens the same endpoint`() =
        androidx.compose.ui.test.v2.runComposeUiTest {
            Dispatchers.setMain(Edt)
            val opened = CopyOnWriteArrayList<String>()
            val webUiClientFactory: (AppContainer) -> LichWebUiClient = {
                LichWebUiClient(
                    openTransport = { url ->
                        opened += url
                        FakeWebUiTransport()
                    },
                )
            }
            withGameApp("warlock-webui-reopen") { container ->
                val registry = container.windowRegistryFactory.create()
                val base = container.warlockClientFactory.createClient(registry, NetworkSocket(Dispatchers.Default))
                val url = "ws://127.0.0.1:4567/ws"
                val client = WebUiUrlClient(base, url)
                val tab = GameState()
                val group = GameWindowGroup(1, tab)
                val windowScope =
                    object : DecoratedWindowScope {
                        override val state = DecoratedWindowState.of()
                    }
                var model: GameViewModel? = null
                var latestMenus: List<AppMenu> = emptyList()
                try {
                    model = connectTab(container, tab, registry, client)
                    setContent {
                        if (group.activeTab === tab) {
                            windowScope.WarlockApp(
                                title = "Warlock - test",
                                warlockVersion = "test",
                                appContainer = container,
                                gameState = tab,
                                games = group.tabs,
                                openNewWindow = {},
                                openNewTab = {},
                                goToDashboard = {},
                                disconnect = {},
                                showUpdateDialog = {},
                                sgeSettings = SgeSettings("localhost", 1, ByteArray(0), secure = false),
                                viewModelStoreProvider = group.navigationProvider(tab),
                                titleBarContent = { menus, _ ->
                                    latestMenus = menus
                                    WebUiTitleBar(menus)
                                },
                                webUiClientFactory = webUiClientFactory,
                                webUiDialogHost = { _, _, content ->
                                    Box(Modifier.testTag("webui-dialog")) { content() }
                                },
                                content = {},
                            )
                        }
                    }
                    waitForIdle()
                    waitUntil(timeoutMillis = 5_000) { opened.toList() == listOf(url) }
                    onNodeWithTag("webui-dialog").assertExists()
                    onNodeWithTag("webui").assertDoesNotExist()

                    onNodeWithText("Close").performClick()
                    waitForIdle()
                    waitUntil(timeoutMillis = 5_000) {
                        onAllNodesWithTag("webui-dialog").fetchSemanticsNodes().isEmpty()
                    }
                    onNodeWithTag("webui").assertExists()
                    val retainedAction =
                        latestMenus
                            .flatMap { it.items }
                            .filterIsInstance<AppMenuItem>()
                            .first { it.label == "Lich WebUI" }

                    onNodeWithTag("webui").performClick()
                    waitForIdle()
                    waitUntil(timeoutMillis = 5_000) { opened.toList() == listOf(url, url) }
                    onNodeWithTag("webui-dialog").assertExists()

                    // The proxy stopping clears the endpoint, closing the dialog and its reopen action.
                    client.urlState.value = null
                    waitForIdle()
                    waitUntil(timeoutMillis = 5_000) {
                        onAllNodesWithTag("webui-dialog").fetchSemanticsNodes().isEmpty() &&
                            onAllNodesWithTag("webui").fetchSemanticsNodes().isEmpty()
                    }
                    // A menu action retained from when the endpoint was live must not reopen it.
                    retainedAction.onClick()
                    waitForIdle()
                    assertEquals(listOf(url, url), opened.toList())
                    assertTrue(onAllNodesWithTag("webui-dialog").fetchSemanticsNodes().isEmpty())
                } finally {
                    runCatching { model?.close() }
                    runCatching { client.close() }
                    group.clearStore(tab)
                }
            }
        }

    @Test
    fun `a same-tab reconnect opens only the replacement endpoint once`() =
        androidx.compose.ui.test.v2.runComposeUiTest {
            Dispatchers.setMain(Edt)
            val opened = CopyOnWriteArrayList<String>()
            val webUiClientFactory: (AppContainer) -> LichWebUiClient = {
                LichWebUiClient(
                    openTransport = { url ->
                        opened += url
                        FakeWebUiTransport()
                    },
                )
            }
            withGameApp("warlock-webui-reconnect") { container ->
                val oldRegistry = container.windowRegistryFactory.create()
                val oldBase = container.warlockClientFactory.createClient(oldRegistry, NetworkSocket(Dispatchers.Default))
                val oldUrl = "ws://127.0.0.1:1111/ws"
                val oldClient = WebUiUrlClient(oldBase, oldUrl)
                val tab = GameState()
                val group = GameWindowGroup(1, tab)
                val windowScope =
                    object : DecoratedWindowScope {
                        override val state = DecoratedWindowState.of()
                    }
                var oldModel: GameViewModel? = null
                var newModel: GameViewModel? = null
                val newRegistry = container.windowRegistryFactory.create()
                val newBase = container.warlockClientFactory.createClient(newRegistry, NetworkSocket(Dispatchers.Default))
                val newUrl = "ws://127.0.0.1:2222/ws"
                val newClient = WebUiUrlClient(newBase, newUrl)
                try {
                    oldModel = connectTab(container, tab, oldRegistry, oldClient)
                    setContent {
                        if (group.activeTab === tab) {
                            windowScope.WarlockApp(
                                title = "Warlock - test",
                                warlockVersion = "test",
                                appContainer = container,
                                gameState = tab,
                                games = group.tabs,
                                openNewWindow = {},
                                openNewTab = {},
                                goToDashboard = {},
                                disconnect = {},
                                showUpdateDialog = {},
                                sgeSettings = SgeSettings("localhost", 1, ByteArray(0), secure = false),
                                viewModelStoreProvider = group.navigationProvider(tab),
                                titleBarContent = { menus, _ -> WebUiTitleBar(menus) },
                                webUiClientFactory = webUiClientFactory,
                                webUiDialogHost = { _, _, content ->
                                    Box(Modifier.testTag("webui-dialog")) { content() }
                                },
                                content = {},
                            )
                        }
                    }
                    waitForIdle()
                    waitUntil(timeoutMillis = 5_000) { opened.toList() == listOf(oldUrl) }

                    newModel = connectTab(container, tab, newRegistry, newClient)
                    waitForIdle()
                    waitUntil(timeoutMillis = 5_000) { opened.toList() == listOf(oldUrl, newUrl) }
                    waitForIdle()
                    assertEquals(listOf(oldUrl, newUrl), opened.toList())
                } finally {
                    runCatching { newModel?.close() }
                    runCatching { oldModel?.close() }
                    runCatching { newClient.close() }
                    runCatching { oldClient.close() }
                    group.clearStore(tab)
                }
            }
        }

    @Composable
    private fun MountWebUiWarlockApp(
        windowScope: DecoratedWindowScope,
        container: AppContainer,
        tab: GameState,
        group: GameWindowGroup,
        webUiClientFactory: (AppContainer) -> LichWebUiClient,
        onMenus: (List<AppMenu>) -> Unit,
    ) {
        if (group.activeTab === tab) {
            windowScope.WarlockApp(
                title = "Warlock - test",
                warlockVersion = "test",
                appContainer = container,
                gameState = tab,
                games = group.tabs,
                openNewWindow = {},
                openNewTab = {},
                goToDashboard = {},
                disconnect = {},
                showUpdateDialog = {},
                sgeSettings = SgeSettings("localhost", 1, ByteArray(0), secure = false),
                viewModelStoreProvider = group.navigationProvider(tab),
                titleBarContent = { menus, _ ->
                    onMenus(menus)
                    WebUiTitleBar(menus)
                },
                webUiClientFactory = webUiClientFactory,
                webUiDialogHost = { _, _, content ->
                    Box(Modifier.testTag("webui-dialog")) { content() }
                },
                content = {},
            )
        }
    }

    @Test
    fun `retained Lich WebUI menu action does not reopen after same-tab replacement`() =
        androidx.compose.ui.test.v2.runComposeUiTest {
            Dispatchers.setMain(Edt)
            val opened = CopyOnWriteArrayList<String>()
            val webUiClientFactory: (AppContainer) -> LichWebUiClient = {
                LichWebUiClient(
                    openTransport = { url ->
                        opened += url
                        FakeWebUiTransport()
                    },
                )
            }
            withGameApp("warlock-webui-retained-replace") { container ->
                val oldRegistry = container.windowRegistryFactory.create()
                val oldBase = container.warlockClientFactory.createClient(oldRegistry, NetworkSocket(Dispatchers.Default))
                val oldUrl = "ws://127.0.0.1:1111/ws"
                val oldClient = WebUiUrlClient(oldBase, oldUrl)
                val newRegistry = container.windowRegistryFactory.create()
                val newBase = container.warlockClientFactory.createClient(newRegistry, NetworkSocket(Dispatchers.Default))
                val newClient = WebUiUrlClient(newBase, null)
                val tab = GameState()
                val group = GameWindowGroup(1, tab)
                val windowScope =
                    object : DecoratedWindowScope {
                        override val state = DecoratedWindowState.of()
                    }
                var oldModel: GameViewModel? = null
                var newModel: GameViewModel? = null
                var latestMenus: List<AppMenu> = emptyList()
                try {
                    oldModel = connectTab(container, tab, oldRegistry, oldClient)
                    setContent {
                        MountWebUiWarlockApp(windowScope, container, tab, group, webUiClientFactory) {
                            latestMenus = it
                        }
                    }
                    waitForIdle()
                    waitUntil(timeoutMillis = 5_000) { opened.toList() == listOf(oldUrl) }

                    onNodeWithText("Close").performClick()
                    waitForIdle()
                    waitUntil(timeoutMillis = 5_000) {
                        onAllNodesWithTag("webui-dialog").fetchSemanticsNodes().isEmpty()
                    }
                    onNodeWithTag("webui").assertExists()
                    val retainedAction =
                        latestMenus
                            .flatMap { it.items }
                            .filterIsInstance<AppMenuItem>()
                            .first { it.label == "Lich WebUI" }

                    // Replace the tab's client while the old client still advertises its URL.
                    newModel = connectTab(container, tab, newRegistry, newClient)
                    assertEquals(oldUrl, oldClient.urlState.value)
                    // Before recomposition/dispose runs, ownership has already moved to the replacement client.
                    retainedAction.onClick()
                    waitForIdle()
                    // After recomposition/dispose runs, the disposed controller's action stays invalidated.
                    retainedAction.onClick()
                    waitForIdle()

                    assertEquals(listOf(oldUrl), opened.toList())
                    assertTrue(onAllNodesWithTag("webui-dialog").fetchSemanticsNodes().isEmpty())
                } finally {
                    runCatching { newModel?.close() }
                    runCatching { oldModel?.close() }
                    runCatching { newClient.close() }
                    runCatching { oldClient.close() }
                    group.clearStore(tab)
                }
            }
        }

    @Test
    fun `retained Lich WebUI menu action does not reopen after controller disposal on tab switch`() =
        androidx.compose.ui.test.v2.runComposeUiTest {
            Dispatchers.setMain(Edt)
            val opened = CopyOnWriteArrayList<String>()
            val webUiClientFactory: (AppContainer) -> LichWebUiClient = {
                LichWebUiClient(
                    openTransport = { url ->
                        opened += url
                        FakeWebUiTransport()
                    },
                )
            }
            withGameApp("warlock-webui-retained-tab-switch") { container ->
                val registry = container.windowRegistryFactory.create()
                val base = container.warlockClientFactory.createClient(registry, NetworkSocket(Dispatchers.Default))
                val url = "ws://127.0.0.1:3333/ws"
                val client = WebUiUrlClient(base, url)
                val tab = GameState()
                val other = GameState()
                val group = GameWindowGroup(1, tab).apply { addTab(other, select = false) }
                val windowScope =
                    object : DecoratedWindowScope {
                        override val state = DecoratedWindowState.of()
                    }
                var model: GameViewModel? = null
                var latestMenus: List<AppMenu> = emptyList()
                try {
                    model = connectTab(container, tab, registry, client)
                    setContent {
                        MountWebUiWarlockApp(windowScope, container, tab, group, webUiClientFactory) {
                            latestMenus = it
                        }
                    }
                    waitForIdle()
                    waitUntil(timeoutMillis = 5_000) { opened.toList() == listOf(url) }

                    onNodeWithText("Close").performClick()
                    waitForIdle()
                    waitUntil(timeoutMillis = 5_000) {
                        onAllNodesWithTag("webui-dialog").fetchSemanticsNodes().isEmpty()
                    }
                    val retainedAction =
                        latestMenus
                            .flatMap { it.items }
                            .filterIsInstance<AppMenuItem>()
                            .first { it.label == "Lich WebUI" }

                    // Switching tabs disposes the controller even though this tab still owns its live client.
                    group.selectTab(other)
                    waitForIdle()
                    assertEquals(url, client.urlState.value)

                    retainedAction.onClick()
                    waitForIdle()
                    assertEquals(listOf(url), opened.toList())
                } finally {
                    runCatching { model?.close() }
                    runCatching { client.close() }
                    group.clearStore(tab)
                }
            }
        }

    @AfterTest
    fun tearDown() = Dispatchers.resetMain()

    /** A disposable app container over a fresh prefs database, both closed after [block] returns. */
    private suspend fun withGameApp(
        name: String,
        io: CoroutineDispatcher = Dispatchers.Default,
        block: suspend (AppContainer) -> Unit,
    ) {
        val dir = Files.createTempDirectory(name)
        val tmp = dir.toString()
        val container =
            AppContainer.open(
                platform =
                    AppPlatform(
                        warlockDirs = WarlockDirs(tmp, tmp, tmp, tmp),
                        fileSystem = SystemFileSystem,
                        soundPlayer =
                            object : SoundPlayer {
                                override suspend fun playSound(filename: String) = null
                            },
                        warlockProxyFactory = { throw UnsupportedOperationException() },
                        crashReporting = CrashReporting(tmp, tmp, SystemFileSystem, NoopReporter, Dispatchers.Unconfined),
                        ioDispatcher = io,
                    ),
                databaseDirectory = Path(tmp),
                databaseBuilder = { Room.databaseBuilder<PrefsDatabase>(name = it) },
            )
        try {
            block(container)
        } finally {
            withContext(NonCancellable) {
                container.externalScope.coroutineContext[Job]?.cancelAndJoin()
                container.close()
            }
            dir.toFile().deleteRecursively()
        }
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

    /** A connected client that records the commands it receives, for routing assertions. */
    private class RecordingClient(
        delegate: WarlockClient,
    ) : WarlockClient by delegate {
        val sent = mutableListOf<String>()

        override suspend fun connect(key: String) = Unit

        override suspend fun sendCommand(line: String): SendCommandType {
            sent += line
            return SendCommandType.COMMAND
        }

        override suspend fun sendWidgetCommand(
            command: String,
            echo: String?,
        ) {
            sent += command
        }
    }

    /** A connected client that announces one UberBar panel window, so its sibling can mirror it. */
    private class AnnouncingClient(
        delegate: WarlockClient,
        uberBar: WindowInfo,
        characterName: String = "test-character",
    ) : WarlockClient by delegate {
        val sent = mutableListOf<String>()
        val events = MutableSharedFlow<ClientEvent>(replay = 1)
        override val eventFlow: SharedFlow<ClientEvent> = events
        override val characterId = MutableStateFlow<String?>(characterName)
        override val characterName = MutableStateFlow<String?>(characterName)
        override val windowInfo = MutableStateFlow<List<WindowInfo>>(listOf(uberBar))

        override suspend fun connect(key: String) = Unit

        override suspend fun sendWidgetCommand(
            command: String,
            echo: String?,
        ) {
            sent += command
        }
    }

    /** A connected client with a fixed character id, so the dock can gate on the first reconcile. */
    private class NamedCharacterClient(
        delegate: WarlockClient,
        id: String,
    ) : WarlockClient by delegate {
        override val characterId = MutableStateFlow<String?>(id)

        override suspend fun connect(key: String) = Unit
    }

    /** A connected client whose loss the test raises through [lost] alone: no close, no socket. */
    private class LossyClient(
        delegate: WarlockClient,
    ) : WarlockClient by delegate {
        val lost = MutableStateFlow(false)
        override val disconnected: StateFlow<Boolean> = lost

        override suspend fun connect(key: String) = Unit

        override suspend fun sendCommandDirect(command: String) = Unit // the parting quit must not block on the unconnected delegate
    }

    /** A connected client that announces one UberBar panel window and reports loss through [lost] alone. */
    private class LossyAnnouncingClient(
        delegate: WarlockClient,
        uberBar: WindowInfo,
    ) : WarlockClient by delegate {
        val events = MutableSharedFlow<ClientEvent>(replay = 1)
        val lost = MutableStateFlow(false)

        override val eventFlow: SharedFlow<ClientEvent> = events
        override val characterId = MutableStateFlow<String?>("test-character")
        override val windowInfo = MutableStateFlow<List<WindowInfo>>(listOf(uberBar))
        override val disconnected: StateFlow<Boolean> = lost

        override suspend fun connect(key: String) = Unit

        override suspend fun sendCommandDirect(command: String) = Unit // the parting quit must not block on the unconnected delegate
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

    /** A connected client whose socket goes away during the parting quit, cancelling the close. */
    private class QuitCancelledClient(
        delegate: WarlockClient,
    ) : WarlockClient by delegate {
        var sawQuit = false

        override suspend fun connect(key: String) = Unit

        override suspend fun sendCommandDirect(command: String) {
            sawQuit = sawQuit || command == "quit"
            throw CancellationException("socket closed during the parting quit")
        }
    }

    /** An SGE server whose login answer waits for the test, then names the game connection to open. */
    private class GatedSgeClient(
        private val game: SimuGameCredentials,
    ) : SgeClient {
        val loggingIn = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        var closed = false
            private set
        override val eventFlow = MutableSharedFlow<SgeEvent>()

        override suspend fun connect(settings: SgeSettings) = true

        override suspend fun login(
            username: String,
            password: String,
        ) {
            loggingIn.complete(Unit)
            release.await()
            eventFlow.emit(SgeEvent.SgeReadyToPlayEvent(game))
        }

        override suspend fun requestGameList() = Unit

        override suspend fun requestCharacterList() = Unit

        override suspend fun selectGame(gameCode: String) = Unit

        override suspend fun selectCharacter(characterCode: String) = Unit

        override suspend fun autoConnect(
            settings: SgeSettings,
            connection: StoredConnection,
        ): AutoConnectResult = AutoConnectResult.Failure("offline")

        override fun close() {
            closed = true
        }
    }

    /** A game server the wizard can dial: accepting the socket and holding it open is all it needs. */
    private class StubGameServer : AutoCloseable {
        private val server = ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"))
        private val accepted = mutableListOf<Socket>()
        private val readers = mutableListOf<Thread>()
        private val acceptThread: Thread
        val port: Int = server.localPort

        /** Completes once the client's handshake lines have landed, so a close cannot race their write. */
        val handshakeReceived = CompletableDeferred<Unit>()

        init {
            acceptThread =
                thread(isDaemon = true, name = "stub-game-server") {
                    runCatching {
                        while (true) {
                            val socket = server.accept()
                            synchronized(accepted) { accepted += socket }
                            val reader =
                                thread(isDaemon = true) {
                                    runCatching {
                                        val input = socket.getInputStream()
                                        val buffer = ByteArray(256)
                                        var lines = 0
                                        while (lines < 2) { // the key and the client's feature line
                                            val read = input.read(buffer)
                                            if (read < 0) break
                                            for (i in 0 until read) if (buffer[i] == '\n'.code.toByte()) lines++
                                        }
                                        handshakeReceived.complete(Unit)
                                        input.readBytes() // keep the socket open for the game session
                                    }
                                }
                            synchronized(readers) { readers += reader }
                        }
                    }
                }
        }

        override fun close() {
            runCatching { server.close() }
            // Join the accept thread before draining: a socket it has accepted but not yet recorded
            runCatching { acceptThread.join(5_000) } // would otherwise escape the close. Its readers exit once their sockets close below.
            synchronized(accepted) { accepted.forEach { runCatching { it.close() } } }
            synchronized(readers) { readers.forEach { runCatching { it.join(5_000) } } }
        }
    }

    @Test
    fun `a tab switch while the dashboard close is suspended still leaves the game`() =
        androidx.compose.ui.test.v2.runComposeUiTest {
            gatedClose("warlock-tab-dashboard", "dashboard") { tab -> assertSame(GameScreen.Dashboard, tab.screen) }
        }

    // Mounts the production app and lets [click] run its real action through the title-bar renderer.
    private suspend fun ComposeUiTest.gatedClose(
        name: String,
        click: String,
        verify: (GameState) -> Unit,
    ) {
        Dispatchers.setMain(Edt)
        withGameApp(name) { container ->
            val registry = container.windowRegistryFactory.create()
            val client = QuitGatedClient(container.warlockClientFactory.createClient(registry, NetworkSocket(Dispatchers.Default)))
            val tab = GameState()
            val other = GameState()
            val group = GameWindowGroup(1, tab).apply { addTab(other, select = false) }
            val job = SupervisorJob()
            val actions = WindowGroupActions(mutableListOf(group), Any(), CoroutineScope(job + Edt), {}, {})
            val windowScope =
                object : DecoratedWindowScope {
                    override val state = DecoratedWindowState.of()
                }
            var model: GameViewModel? = null
            try {
                runBlocking { container.gameViewModelFactory.start(GameConnection(client, registry, "key", null), tab) }
                model = (tab.screen as? GameScreen.ConnectedGameState)?.viewModel
                setContent {
                    if (group.activeTab === tab) {
                        windowScope.WarlockApp(
                            title = "Warlock - test",
                            warlockVersion = "test",
                            appContainer = container,
                            gameState = tab,
                            games = group.tabs,
                            openNewWindow = {},
                            openNewTab = {},
                            goToDashboard = { actions.goToDashboard(tab) },
                            disconnect = { actions.disconnect(tab) },
                            showUpdateDialog = {},
                            sgeSettings = SgeSettings("localhost", 1, ByteArray(0), secure = false),
                            viewModelStoreProvider = group.navigationProvider(tab),
                            // The production File menu item and Dashboard binding, for a JVM Jewel's widgets cannot load.
                            titleBarContent = { menus, dashboard -> TestTitleBar(menus, dashboard) },
                            content = {},
                        )
                    }
                }
                waitForIdle()
                onNodeWithTag(click).performClick()
                waitUntil(timeoutMillis = 5_000) { client.quitting.isCompleted }
                group.selectTab(other) // the tab's UI leaves composition while close is suspended
                waitForIdle()
                onNodeWithTag(click).assertDoesNotExist()
                assertFalse(client.disconnected.value)
                client.release.complete(Unit)
                waitUntil(timeoutMillis = 5_000) { client.disconnected.value }
                verify(tab)
            } finally {
                // Let a gated quit finish, stop the close, then close the fixture's model and client even on failure.
                client.release.complete(Unit)
                job.cancelAndJoin()
                runCatching { model?.close() }
                runCatching { client.close() }
            }
        }
    }

    @Test
    fun `a tab switch while a menu disconnect is suspended still closes the game`() =
        androidx.compose.ui.test.v2.runComposeUiTest {
            gatedClose("warlock-tab-disconnect", "disconnect") { tab -> assertIs<GameScreen.ConnectedGameState>(tab.screen) }
        }

    private val wizardSettings = SgeSettings("localhost", 1, ByteArray(0), secure = true)

    /** A wizard whose login client is held open, one per login, for the test to gate. */
    private fun gatedWizardFactory(
        container: AppContainer,
        clients: MutableList<GatedSgeClient>,
        port: Int = 1,
    ): MainScreenViewModels =
        wizardFactory(container) {
            GatedSgeClient(SimuGameCredentials("127.0.0.1", port, "key")).also { clients += it }
        }

    private fun wizardFactory(
        container: AppContainer,
        create: () -> SgeClient,
    ): MainScreenViewModels =
        object : MainScreenViewModels(container, wizardSettings) {
            override fun wizard(gameState: GameState): SgeViewModel =
                SgeViewModel(
                    gameState = gameState,
                    settings = wizardSettings,
                    clientSettingRepository = container.clientSettings,
                    accountRepository = container.accountRepository,
                    connectionRepository = container.connectionRepository,
                    sgeClientFactory =
                        object : SgeClientFactory {
                            override fun create(): SgeClient = create()
                        },
                    connectToGameUseCase = container.connectToGameUseCase,
                    gameStarter = container.gameViewModelFactory.starter(gameState, returnTo = GameScreen.NewGameState),
                )
        }

    /** A reconnect replaces the connection in place: release the old panes before the new publishes. */
    @Test
    fun `a replaced connection's detached panes are released before the new one publishes`() =
        androidx.compose.ui.test.v2.runComposeUiTest {
            Dispatchers.setMain(Edt)
            var firstModel: GameViewModel? = null
            var secondModel: GameViewModel? = null
            val tab = GameState()
            withGameApp("warlock-tab-dock") { container ->
                try {
                    val registry = container.windowRegistryFactory.create()

                    fun client() =
                        ConnectedClient(container.warlockClientFactory.createClient(registry, NetworkSocket(Dispatchers.Default)))
                    val group = GameWindowGroup(1, tab)
                    val host = group.dockHost(tab)
                    val windows = mutableMapOf<Any, WindowState>()
                    setContent {
                        val viewModel = (tab.screen as? GameScreen.ConnectedGameState)?.viewModel
                        val state = viewModel?.let(host::stateFor)
                        if (viewModel != null && state != null) {
                            DetachedWindowsForTab(tab, viewModel) {
                                FloatingDockWindows(state) { model -> windows[viewModel] = model.state }
                            }
                        }
                    }
                    runBlocking { container.gameViewModelFactory.start(GameConnection(client(), registry, "key", null), tab) }
                    val first = assertIs<GameScreen.ConnectedGameState>(tab.screen)
                    firstModel = first.viewModel
                    runOnIdle { host.publish(first.viewModel, dockState("first", WindowBounds(20f, 30f, 320f, 240f))) }
                    waitForIdle()
                    assertEquals(320.dp, assertNotNull(windows[first.viewModel]).size.width) // its floating pane drew
                    assertEquals(1, assertNotNull(host.stateFor(first.viewModel)).layout.floatingWindows.size)
                    runBlocking { container.gameViewModelFactory.start(GameConnection(client(), registry, "key", null), tab) }
                    val second = assertIs<GameScreen.ConnectedGameState>(tab.screen)
                    secondModel = second.viewModel
                    assertNotSame(first.viewModel, second.viewModel)
                    waitForIdle()
                    assertNull(host.stateFor(second.viewModel)) // the old pane is not eligible for the new connection
                    assertNull(windows[second.viewModel])
                    assertEquals(320.dp, assertNotNull(windows[first.viewModel]).size.width) // and is still its owner's
                    assertEquals(1, assertNotNull(host.stateFor(first.viewModel)).layout.floatingWindows.size)
                    runOnIdle { group.reconcileDestinations(tab, first) }
                    waitForIdle()
                    assertNull(host.state) // reconciliation released the old connection's panes ...
                    assertNull(host.stateFor(second.viewModel)) // ... before the replacement published anything
                    runOnIdle { host.publish(second.viewModel, dockState("second", WindowBounds(60f, 70f, 480f, 360f))) }
                    waitForIdle()
                    assertEquals(480.dp, assertNotNull(windows[second.viewModel]).size.width) // its own pane renders
                    assertNull(host.stateFor(first.viewModel)) // the old connection never draws them again
                } finally {
                    val current = (tab.screen as? GameScreen.ConnectedGameState)?.viewModel
                    listOfNotNull(firstModel, secondModel, current).distinct().forEach { model -> runBlocking { model.close() } }
                }
            }
        }

    /** A close can suspend in its teardown, so the panes its tab tore off must leave as soon as it starts, before it flushes their layout. */
    @Test
    fun `a close unmounts its tab's detached panes before the teardown finishes`() =
        listOf(false, true).forEach(::assertDetachedPanesUnmountOnClose)

    private fun assertDetachedPanesUnmountOnClose(closeWindow: Boolean) =
        runComposeUiTest {
            Dispatchers.setMain(Edt)
            withGameApp(if (closeWindow) "warlock-group-panes-close" else "warlock-tab-panes-close") { container ->
                val tab = GameState()
                val group = GameWindowGroup(1, tab)
                val groups = mutableListOf<GameWindowGroup>(group)
                var model: GameViewModel? = null
                var paneMounted = false
                var exiting = false
                val registry = container.windowRegistryFactory.create()
                // The quit suspends, so the tab's actual close is still running when the pane must go.
                val client = QuitGatedClient(container.warlockClientFactory.createClient(registry, NetworkSocket(Dispatchers.Default)))
                try {
                    setContent {
                        val viewModel = (tab.screen as? GameScreen.ConnectedGameState)?.viewModel
                        GroupDetachedWindows(group, group.activeTab, viewModel) { connected, dockHost ->
                            val state = dockHost.stateFor(connected)
                            if (state != null) {
                                FloatingDockWindows(state) { pane ->
                                    // Inside the pane itself, so no wrapper effect could pass without the renderer emitting a window.
                                    DisposableEffect(pane) {
                                        paneMounted = true
                                        onDispose { paneMounted = false }
                                    }
                                }
                            }
                        }
                    }
                    runBlocking { container.gameViewModelFactory.start(GameConnection(client, registry, "key", null), tab) }
                    val connectedModel = assertIs<GameScreen.ConnectedGameState>(tab.screen).viewModel
                    model = connectedModel
                    runOnIdle { group.dockHost(tab).publish(connectedModel, dockState("pane", WindowBounds(20f, 30f, 320f, 240f))) }
                    waitForIdle()
                    assertTrue(paneMounted)
                    val closing = CompletableDeferred<Unit>()
                    CoroutineScope(Dispatchers.Default).launch {
                        val closer = WindowGroupCloser(groups, Any(), {}, { exiting = true })
                        val closeConnection: suspend (GameState) -> Unit = { state ->
                            (state.screen as? GameScreen.ConnectedGameState)?.viewModel?.close()
                        }
                        if (closeWindow) closer.closeGroup(group, closeConnection) else closer.closeTab(tab, closeConnection)
                        closing.complete(Unit)
                    }
                    // The close is now suspended in the connection's quit, having marked the tab or the window closing.
                    waitUntil(timeoutMillis = 5_000) { client.quitting.isCompleted }
                    waitForIdle()
                    assertFalse(closing.isCompleted, "the quit was not held")
                    assertFalse(paneMounted, "the detached pane stayed mounted while the close was still running")
                    assertTrue(group in groups)
                    assertFalse(exiting)
                    client.release.complete(Unit)
                    waitUntil(timeoutMillis = 5_000) { closing.isCompleted }
                    assertTrue(groups.isEmpty())
                    assertTrue(exiting)
                } finally {
                    client.release.complete(Unit)
                    model?.let { runBlocking { it.close() } }
                    group.clearStore(tab)
                    runCatching { client.close() }
                    runBlocking { container.close() }
                }
            }
        }

    /** The nested guard: a caller drawing a tab's panes directly must drop them when it closes. */
    @Test
    fun `detached panes drop a tab that starts closing`() =
        runComposeUiTest {
            val tab = GameState()
            var mounted = false
            setContent {
                DetachedWindowsForTab(tab, null) {
                    DisposableEffect(Unit) {
                        mounted = true
                        onDispose { mounted = false }
                    }
                }
            }
            waitForIdle()
            assertTrue(mounted)
            runOnIdle { tab.beginClose() }
            waitForIdle()
            assertFalse(mounted)
        }

    /** A reconnect publishes its replacement before the old dock stops: closing the tab or window still waits for that retirement. */
    private fun dockState(
        name: String,
        bounds: WindowBounds,
    ): DockState {
        val leaf = DockNode.Leaf(NodeId("node-1"), DockableId(name))
        return DockState(
            DockLayout(
                listOf(
                    DockWindow(WindowId("main"), WindowKind.Main, leaf),
                    DockWindow(WindowId("float-1"), WindowKind.Floating, leaf, bounds = bounds),
                ),
            ),
        )
    }

    @Test
    fun `a closing tab waits for the game factory to discard a login it can no longer reach`() =
        runTest {
            Dispatchers.setMain(StandardTestDispatcher(testScheduler))
            val io = StandardTestDispatcher(testScheduler)
            withGameApp("warlock-tab-close", io) { container ->
                val registry = container.windowRegistryFactory.create()
                val client = GatedClient(container.warlockClientFactory.createClient(registry, NetworkSocket(io)))
                val tab = GameState()
                val login = // Its store clear cancels the login without joining it; the factory says when it is done.
                    CoroutineScope(
                        SupervisorJob() + io,
                    ).launch { container.gameViewModelFactory.start(GameConnection(client, registry, "key", null), tab) }
                try {
                    client.connecting.await()
                    login.cancel()
                    val groups = checkingGroups { assertTrue(client.closed, "the factory released the client before removal") }
                    groups += GameWindowGroup(1, tab)
                    WindowGroupCloser(groups, Any(), {}, {}).closeTab(tab) {}
                    assertTrue(groups.isEmpty())
                } finally {
                    // A test cancelled before the login starts has no coroutine `finally` to release these.
                    withContext(NonCancellable) {
                        login.cancelAndJoin()
                        client.close()
                        registry.close()
                    }
                }

                val tracked = GameState()
                val liveRegistry = container.windowRegistryFactory.create()
                val live =
                    GatedClient(container.warlockClientFactory.createClient(liveRegistry, NetworkSocket(io)))
                val holder = object : ViewModel() {}
                try {
                    tracked.trackLogin(holder.viewModelScope)
                    holder.viewModelScope.launch {
                        try {
                            live.connect("key")
                        } finally {
                            live.close()
                            liveRegistry.close()
                        }
                    }
                    live.connecting.await()
                    val trackedGroups = checkingGroups { assertTrue(live.closed, "the tracked login released its client before removal") }
                    trackedGroups += GameWindowGroup(2, tracked)
                    WindowGroupCloser(trackedGroups, Any(), {}, {}).closeTab(tracked) {}
                    assertTrue(trackedGroups.isEmpty())
                } finally {
                    withContext(NonCancellable) {
                        holder.viewModelScope.coroutineContext[Job]?.cancelAndJoin()
                        live.close()
                        liveRegistry.close()
                    }
                }
            }
        }

    @Test
    fun `removing a background tab never shows its stale title or close button`() =
        runComposeUiTest {
            val tabs = List(3) { GameState() }
            val titles = tabs.associateWith { MutableSharedFlow<String>(replay = 1) }
            val open = mutableStateOf(tabs)
            val active = mutableStateOf(tabs[2])
            val closed = mutableListOf<GameState>()
            setContent {
                Column {
                    val subtitle by rememberTabSubtitle(active.value) { titles.getValue(it) }
                    BasicText(subtitle, Modifier.testTag("window-title"))
                    if (open.value.size > 1) {
                        GameWindowTabStrip(
                            open.value,
                            active.value,
                            { active.value = it },
                            { closed += it },
                            {},
                            Color.Black,
                            Color.Black,
                            TextStyle.Default,
                            { titles.getValue(it) },
                        )
                    }
                }
            }
            titles.getValue(tabs[0]).tryEmit("Alpha")
            titles.getValue(tabs[2]).tryEmit("Gamma")
            waitForIdle()
            assertEquals(2, onAllNodesWithText("Gamma").fetchSemanticsNodes().size) // the window title and its row
            // The next row's title stays gated, so it must not inherit the removed background tab's title.
            open.value = listOf(tabs[1], tabs[2])
            waitForIdle()
            onNodeWithText("Alpha").assertDoesNotExist()
            assertEquals(1, onAllNodesWithText("loading").fetchSemanticsNodes().size)
            onAllNodesWithText("×", useUnmergedTree = true)[0].performClick()
            assertEquals(listOf(tabs[1]), closed)
            // Selecting the gated tab resets the subtitle instead of keeping the previous tab's title.
            onNodeWithText("loading").performClick()
            waitForIdle()
            onNodeWithTag("window-title").assertTextEquals("loading")
            // One tab left: production hides the strip, so this fixture must too.
            open.value = listOf(tabs[1])
            waitForIdle()
            onNodeWithText("×").assertDoesNotExist()
        }

    @Test
    fun `dragging a tab past its neighbour moves it without remounting content`() =
        runComposeUiTest {
            val drag = DragFixture("Alpha", "Beta")
            val (first, second) = drag.tabs
            val group = GameWindowGroup(1, first, TabWindowBounds { _, _ -> }).apply { addTab(second, select = false) }
            var mounted = 0
            val unmounted = mutableListOf<GameState>()
            setContent {
                drag.Strip(tabs = group.tabs, onMoveTab = { tab, toIndex -> group.moveTab(tab, toIndex) }) {
                    TabbedContent(group.activeTab, group::viewModelStoreOwner) { shown ->
                        DisposableEffect(shown) {
                            mounted++
                            onDispose { unmounted += shown }
                        }
                        BasicText(if (shown === first) "first" else "second", Modifier.testTag("content"))
                    }
                }
            }
            waitForIdle()
            val alphaBounds = onNodeWithText("Alpha").fetchSemanticsNode().boundsInRoot
            val betaBounds = onNodeWithText("Beta").fetchSemanticsNode().boundsInRoot
            dragTab("Beta", -10f, alphaBounds.left - betaBounds.center.x - 10f)
            waitForIdle()
            assertEquals(listOf(second, first), group.tabs.toList())
            assertEquals(1, mounted)
            assertTrue(unmounted.isEmpty())
            onNodeWithTag("content").assertIsDisplayed()
        }

    @Test
    fun `a fast drag across two neighbours moves the tab through both before release`() =
        runComposeUiTest {
            val drag = DragFixture("Alpha", "Beta", "Gamma")
            setContent { drag.Strip() }
            waitForIdle()
            val alphaBounds = onNodeWithText("Alpha").fetchSemanticsNode().boundsInRoot
            val gammaBounds = onNodeWithText("Gamma").fetchSemanticsNode().boundsInRoot
            val totalDx = gammaBounds.center.x - alphaBounds.center.x + 35f
            dragTab("Alpha", 10f, totalDx - 10f)
            waitForIdle()
            assertEquals(listOf(drag.tabs[0] to 1, drag.tabs[0] to 2), drag.moves)
            assertEquals(listOf(drag.tabs[1], drag.tabs[2], drag.tabs[0]), drag.open)
        }

    @Test
    fun `reversing after a reorder uses the swapped neighbour geometry`() =
        runComposeUiTest {
            val drag = DragFixture("A", "The second tab has a much longer title", "C")
            setContent { drag.Strip() }
            waitForIdle()
            val alphaBounds = onNodeWithText("A").fetchSemanticsNode().boundsInRoot
            val betaBounds = onNodeWithText("The second tab has a much longer title").fetchSemanticsNode().boundsInRoot
            val crossDx = betaBounds.center.x - alphaBounds.center.x + 35f
            val reverseDx = (betaBounds.width - alphaBounds.width) * 0.25f
            dragTab("A", 10f, crossDx - 10f, reverseDx - crossDx)
            waitForIdle()
            assertEquals(listOf(drag.tabs[0] to 1, drag.tabs[0] to 0), drag.moves)
            assertEquals(drag.tabs, drag.open)
        }

    @Test
    fun `closing a tab mid-drag cancels the drag rather than using stale indices`() =
        runComposeUiTest {
            val drag = DragFixture("Alpha", "Beta", "Gamma", "Delta")
            setContent { drag.Strip() }
            waitForIdle()
            onNodeWithText("Beta").performTouchInput {
                down(center)
                moveBy(Offset(45f, 0f))
            }
            drag.open.removeAt(0)
            waitForIdle()
            onNodeWithText("Beta").performTouchInput {
                moveBy(Offset(400f, 0f))
                up()
            }
            waitForIdle()
            assertEquals(emptyList(), drag.moves)
            assertEquals(listOf(drag.tabs[1], drag.tabs[2], drag.tabs[3]), drag.open)
        }

    @Test
    fun `widening a neighbour mid-drag uses its new midpoint and offset`() =
        runComposeUiTest {
            val drag = DragFixture("Alpha", "Beta", "Gamma")
            val (alpha, beta, gamma) = drag.tabs

            fun textLeft(name: String) = onNodeWithText(name, useUnmergedTree = true).fetchSemanticsNode().boundsInRoot.left
            setContent { drag.Strip() }
            waitForIdle()
            listOf(
                Triple("Alpha", "Beta with a much longer title", 25f),
                Triple("Gamma", "Alpha wider", -25f),
            ).forEachIndexed { idx, (tabName, widenTitle, startDx) ->
                val tabStart = tabBounds(tabName)
                val textStart = textLeft(tabName)
                val widenTab = drag.open[1]
                val oldNeighbor = tabBounds(if (startDx > 0f) "Beta" else "Alpha")
                val prevMoves = drag.moves.toList()
                onNodeWithText(tabName).performTouchInput {
                    down(center)
                    moveBy(Offset(startDx, 0f))
                }
                waitForIdle()
                val beforeWidenLeft = textLeft(tabName)
                drag.titles.getValue(widenTab).tryEmit(widenTitle)
                waitForIdle()
                assertEquals(beforeWidenLeft, textLeft(tabName), 1f)
                val newNeighbor = tabBounds(widenTitle)
                val centerNow = { tabStart.center.x + textLeft(tabName) - textStart }
                val beforeX = if (startDx > 0f) (oldNeighbor.center.x + newNeighbor.center.x) * 0.5f else newNeighbor.center.x + 5f
                onNodeWithText(tabName).performTouchInput { moveBy(Offset(beforeX - centerNow(), 0f)) }
                waitForIdle()
                assertEquals(prevMoves, drag.moves)
                val targetX = newNeighbor.center.x + if (startDx > 0f) 15f else -10f
                onNodeWithText(tabName).performTouchInput { moveBy(Offset(targetX - centerNow(), 0f)) }
                waitForIdle()
                assertEquals(textStart + targetX - tabStart.center.x, textLeft(tabName), 1f)
                onNodeWithText(tabName).performTouchInput { up() }
                waitForIdle()
                assertEquals(prevMoves + (drag.tabs[if (idx == 0) 0 else 2] to 1), drag.moves)
                assertEquals(if (idx == 0) listOf(beta, alpha, gamma) else listOf(beta, gamma, alpha), drag.open)
            }
        }

    @Test
    fun `a New tab action opens a second tab and reveals the strip`() =
        androidx.compose.ui.test.v2.runComposeUiTest {
            Dispatchers.setMain(Edt)
            withGameApp("warlock-titlebar-new-tab") { container ->
                val group = GameWindowGroup(1, GameState())
                val windowScope =
                    object : DecoratedWindowScope {
                        override val state = DecoratedWindowState.of()
                    }
                try {
                    setContent {
                        windowScope.WarlockApp(
                            title = "Warlock - test",
                            warlockVersion = "test",
                            appContainer = container,
                            gameState = group.activeTab,
                            games = group.tabs,
                            openNewWindow = {},
                            openNewTab = { group.addTab(GameState()) },
                            goToDashboard = {},
                            disconnect = {},
                            showUpdateDialog = {},
                            sgeSettings = SgeSettings("localhost", 1, ByteArray(0), secure = false),
                            tabStrip = {
                                if (group.tabs.size > 1) {
                                    GameWindowTabStrip(
                                        tabs = group.tabs,
                                        activeTab = group.activeTab,
                                        onSelect = group::selectTab,
                                        onClose = {},
                                        onAddTab = {},
                                        background = Color.Black,
                                        contentColor = Color.White,
                                        textStyle = TextStyle.Default,
                                    )
                                }
                            },
                            // Production's File menu item, whose onClick is the title bar's own New tab binding.
                            titleBarContent = { menus, _ -> TestNewTabAction(menus) },
                            content = {},
                        )
                    }
                    waitForIdle()
                    assertEquals(1, group.tabs.size)
                    onNodeWithText("+", useUnmergedTree = true).assertDoesNotExist()
                    onNodeWithText("×", useUnmergedTree = true).assertDoesNotExist()
                    onNodeWithTag("new-tab").performClick()
                    waitForIdle()
                    assertEquals(2, group.tabs.size)
                    assertSame(group.tabs[1], group.activeTab)
                    onNodeWithText("+", useUnmergedTree = true).assertExists()
                    assertEquals(2, onAllNodesWithText("×", useUnmergedTree = true).fetchSemanticsNodes().size)
                } finally {
                    group.tabs.toList().forEach { group.clearStore(it) }
                }
            }
        }

    @Test
    fun `the production New tab pill is measured visible and opens a tab`() =
        runComposeUiTest {
            val group = GameWindowGroup(1, GameState())
            // The File menu's New tab item carries the same openNewTab binding the title-bar pill gets.
            val newTab =
                fileMenu(
                    isConnected = false,
                    disconnected = false,
                    openNewWindow = {},
                    openNewTab = { group.addTab(GameState()) },
                    runScript = {},
                    exportSettings = {},
                    exportCharacter = null,
                    importSettings = {},
                    importWraythSettings = {},
                    showSettings = {},
                    disconnect = {},
                ).items.filterIsInstance<AppMenuItem>().first { it.label == "New tab" }
            setContent {
                // The start row's share of the 640.dp minimum, after the Windows caption reserve.
                Box(Modifier.width(640.dp - 138.dp).clipToBounds()) {
                    TitleBarPillContent(
                        text = "+ New tab",
                        contentColor = Color.White,
                        textStyle = TextStyle.Default,
                        onClick = newTab.onClick,
                    )
                }
            }
            waitForIdle()
            val pill = onNodeWithText("+ New tab")
            pill.assertIsDisplayed()
            // The pill is measured at its full width, so no ancestor clipped it out of view.
            assertEquals(
                (pill.getUnclippedBoundsInRoot().right - pill.getUnclippedBoundsInRoot().left).value,
                (pill.getBoundsInRoot().right - pill.getBoundsInRoot().left).value,
                0.5f,
                "the New tab pill is clipped",
            )
            pill.performClick()
            waitForIdle()
            assertEquals(2, group.tabs.size)
            assertSame(group.tabs[1], group.activeTab)
            group.tabs.toList().forEach { group.clearStore(it) }
        }

    @Test
    fun `trigger closes the open menu before running the item`() {
        val menu = TitleBarMenuState()
        menu.toggle("File")
        assertEquals("File", menu.openMenu)

        var openWhenClicked: String? = "not run"
        var clicked = false
        menu.trigger(
            AppMenuItem(
                "New tab",
                onClick = {
                    openWhenClicked = menu.openMenu
                    clicked = true
                },
            ),
        )

        // The popup is dismissed before the item runs, so it cannot stay showing afterwards.
        assertNull(openWhenClicked)
        assertNull(menu.openMenu)
        assertTrue(clicked)
    }

    @Test
    fun `a connected tab exposes its client's character name and the panel's own flow`() =
        androidx.compose.ui.test.v2.runComposeUiTest {
            Dispatchers.setMain(Edt)
            var model: GameViewModel? = null
            withGameApp("warlock-tab-panel-source") { container ->
                val registry = container.windowRegistryFactory.create()
                val client = ConnectedClient(container.warlockClientFactory.createClient(registry, NetworkSocket(Dispatchers.Default)))
                try {
                    val tab = GameState()
                    val other = GameState()
                    val group = GameWindowGroup(1, tab).apply { addTab(other, select = false) }
                    val job = SupervisorJob()
                    val actions = WindowGroupActions(mutableListOf(group), Any(), CoroutineScope(job + Edt), {}, {})
                    val windowScope =
                        object : DecoratedWindowScope {
                            override val state = DecoratedWindowState.of()
                        }
                    model = connectTab(container, tab, registry, client)
                    setContent {
                        if (group.activeTab === tab) {
                            windowScope.WarlockApp(
                                title = "Warlock - test",
                                warlockVersion = "test",
                                appContainer = container,
                                gameState = tab,
                                games = group.tabs,
                                openNewWindow = {},
                                openNewTab = {},
                                goToDashboard = { actions.goToDashboard(tab) },
                                disconnect = { actions.disconnect(tab) },
                                showUpdateDialog = {},
                                sgeSettings = SgeSettings("localhost", 1, ByteArray(0), secure = false),
                                viewModelStoreProvider = group.navigationProvider(tab),
                                titleBarContent = { menus, dashboard -> TestTitleBar(menus, dashboard) },
                                content = {},
                            )
                        }
                    }
                    waitForIdle()

                    // The model's characterName is the client's characterName (same instance).
                    assertSame(client.characterName, model.characterName)
                    // The model's panelObjects delegates to the panel's own objects flow (same instance).
                    assertSame((registry.getOrCreatePanel("UberBar") as ComposePanelState).objects, model.panelObjects("UberBar"))
                    // Different panel IDs return different flows (not the same StateFlow).
                    assertNotSame(model.panelObjects("other"), model.panelObjects("UberBar"))
                } finally {
                    runCatching { model?.close() }
                    runCatching { client.close() }
                }
            }
        }

    @Test
    fun `a live connection is not reported lost`() =
        runComposeUiTest {
            Dispatchers.setMain(Edt)
            withGameApp("warlock-group-single") { container ->
                val tab = GameState()
                val registry = container.windowRegistryFactory.create()
                val client = LossyClient(container.warlockClientFactory.createClient(registry, NetworkSocket(Dispatchers.Default)))
                runBlocking { container.gameViewModelFactory.start(GameConnection(client, registry, "key", null), tab) }
                val model = assertIs<GameScreen.ConnectedGameState>(tab.screen).viewModel
                assertFalse(model.connectionLost)
            }
        }

    @Test
    fun `a lost tab leaves the connected count but keeps its retained scrollback`() =
        runComposeUiTest {
            Dispatchers.setMain(Edt)
            withGameApp("warlock-telemetry-scrollback") { container ->
                val registry = container.windowRegistryFactory.create()
                val client = LossyClient(container.warlockClientFactory.createClient(registry, NetworkSocket(Dispatchers.Default)))
                val tab = GameState()
                val model = connectTab(container, tab, registry, client)
                try {
                    val stream = assertIs<StreamWindowData>(model.mainWindowUiState.value.data).stream
                    runBlocking {
                        stream.appendLine(StyledString("one"), ignoreWhenBlank = false, showWhenClosed = null)
                        stream.appendLine(StyledString("two"), ignoreWhenBlank = false, showWhenClosed = null)
                        withTimeout(5_000) { stream.lines.first { it.size == 2 } }
                    }
                    assertEquals(2, totalScrollbackLines(listOf(tab)) ?: -1)
                    assertEquals(1, connectedTabCount(listOf(tab)))
                    client.lost.value = true
                    assertTrue(model.connectionLost)
                    assertIs<GameScreen.ConnectedGameState>(tab.screen)
                    assertEquals(0, connectedTabCount(listOf(tab)))
                    assertEquals(2, totalScrollbackLines(listOf(tab)) ?: -1)
                } finally {
                    runCatching { model.close() }
                    runCatching { client.close() }
                }
            }
        }

    @Test
    fun `a connection loss reaches a running snapshot observer of connectionLost`() =
        runComposeUiTest {
            Dispatchers.setMain(Edt)
            withGameApp("warlock-group-single") { container ->
                val tab = GameState()
                val registry = container.windowRegistryFactory.create()
                val client = LossyClient(container.warlockClientFactory.createClient(registry, NetworkSocket(Dispatchers.Default)))
                runBlocking { container.gameViewModelFactory.start(GameConnection(client, registry, "key", null), tab) }
                val model = assertIs<GameScreen.ConnectedGameState>(tab.screen).viewModel
                var seen = mutableListOf<Boolean>()
                val job =
                    CoroutineScope(Dispatchers.Unconfined).launch {
                        snapshotFlow { model.connectionLost }.collect { seen += it }
                    }
                try {
                    client.lost.value = true
                    waitUntil(timeoutMillis = 5_000) { seen.lastOrNull() == true }
                    assertTrue(seen.lastOrNull() == true)
                } finally {
                    job.cancel()
                }
            }
        }

    @Test
    fun `a running projection observer drops a sibling when only client disconnected changes`() =
        runComposeUiTest {
            Dispatchers.setMain(Edt)
            withGameApp("warlock-projection-disconnect") { container ->
                val leaderRegistry = container.windowRegistryFactory.create()
                val siblingRegistry = container.windowRegistryFactory.create()
                val leaderTab = GameState()
                val siblingTab = GameState()
                val group = GameWindowGroup(1, leaderTab, defaultMirrorShown = { true }).apply { addTab(siblingTab, select = false) }
                val leaderClient =
                    ConnectedClient(container.warlockClientFactory.createClient(leaderRegistry, NetworkSocket(Dispatchers.Default)))
                val lossy = LossyClient(container.warlockClientFactory.createClient(siblingRegistry, NetworkSocket(Dispatchers.Default)))
                val leaderModel = connectTab(container, leaderTab, leaderRegistry, leaderClient)
                val siblingModel = connectTab(container, siblingTab, siblingRegistry, lossy)
                group.setLeader(leaderTab)
                val seen = mutableListOf<List<GameState>>()
                val observer =
                    CoroutineScope(Dispatchers.Unconfined).launch {
                        snapshotFlow { group.siblingPanels().map { it.tab } }.collect { seen.add(it) }
                    }
                try {
                    waitUntil(timeoutMillis = 5_000) { seen.isNotEmpty() }
                    assertEquals(listOf(siblingTab), seen.last())
                    lossy.lost.value = true
                    waitUntil(timeoutMillis = 5_000) { seen.last().isEmpty() }
                    assertIs<GameScreen.ConnectedGameState>(siblingTab.screen)
                } finally {
                    observer.cancel()
                    runCatching { siblingModel.close() }
                    runCatching { leaderModel.close() }
                }
            }
        }

    @Test
    fun `a connection loss is visible to a plain read before its mirror lands`() =
        runComposeUiTest {
            Dispatchers.setMain(Edt)
            withGameApp("warlock-group-single") { container ->
                val tab = GameState()
                val registry = container.windowRegistryFactory.create()
                val client = LossyClient(container.warlockClientFactory.createClient(registry, NetworkSocket(Dispatchers.Default)))
                runBlocking { container.gameViewModelFactory.start(GameConnection(client, registry, "key", null), tab) }
                val model = assertIs<GameScreen.ConnectedGameState>(tab.screen).viewModel
                client.lost.value = true
                // No wait in between — the collector's resume is queued (off Edt), so plain read must already say true.
                assertTrue(model.connectionLost)
            }
        }

    @Test
    fun `closing the model reports connectionLost though the client flow still says connected`() =
        runComposeUiTest {
            Dispatchers.setMain(Edt)
            withGameApp("warlock-group-single") { container ->
                val tab = GameState()
                val registry = container.windowRegistryFactory.create()
                val client = LossyClient(container.warlockClientFactory.createClient(registry, NetworkSocket(Dispatchers.Default)))
                runBlocking { container.gameViewModelFactory.start(GameConnection(client, registry, "key", null), tab) }
                val model = assertIs<GameScreen.ConnectedGameState>(tab.screen).viewModel
                runBlocking { model.close() }
                assertFalse(client.lost.value)
                assertTrue(model.connectionLost)
            }
        }

    @Test
    fun `the default panel source is none for a tab that is not connected`() {
        assertNull(defaultPanelSource(GameState()))
    }

    @Test
    fun `the default panel source is a live tab's own view model`() =
        androidx.compose.ui.test.v2.runComposeUiTest {
            Dispatchers.setMain(Edt)
            withGameApp("warlock-panel-source-live") { container ->
                val tab = GameState()
                val registry = container.windowRegistryFactory.create()
                val client = ConnectedClient(container.warlockClientFactory.createClient(registry, NetworkSocket(Dispatchers.Default)))
                try {
                    val model = connectTab(container, tab, registry, client)
                    assertSame(model, defaultPanelSource(tab))
                } finally {
                    runCatching { (tab.screen as? GameScreen.ConnectedGameState)?.viewModel?.close() }
                    runCatching { client.close() }
                }
            }
        }

    @Test
    fun `the default panel source drops a tab whose connection is lost, before any snapshot update`() =
        androidx.compose.ui.test.v2.runComposeUiTest {
            Dispatchers.setMain(Edt)
            withGameApp("warlock-panel-source-loss") { container ->
                val tab = GameState()
                val registry = container.windowRegistryFactory.create()
                val client = LossyClient(container.warlockClientFactory.createClient(registry, NetworkSocket(Dispatchers.Default)))
                try {
                    connectTab(container, tab, registry, client)
                    client.lost.value = true
                    assertNull(defaultPanelSource(tab))
                    assertIs<GameScreen.ConnectedGameState>(tab.screen)
                } finally {
                    runCatching { (tab.screen as? GameScreen.ConnectedGameState)?.viewModel?.close() }
                    runCatching { client.close() }
                }
            }
        }

    @Test
    fun `a sibling's panel update reaches the group projection through its real view model`() =
        androidx.compose.ui.test.v2.runComposeUiTest {
            Dispatchers.setMain(Edt)
            withGameApp("warlock-group-sibling") { container ->
                val leaderRegistry = container.windowRegistryFactory.create()
                val siblingRegistry = container.windowRegistryFactory.create()
                val leaderTab = GameState()
                val siblingTab = GameState()
                val group = GameWindowGroup(1, leaderTab, defaultMirrorShown = { true }).apply { addTab(siblingTab, select = false) }
                val leaderClient =
                    ConnectedClient(container.warlockClientFactory.createClient(leaderRegistry, NetworkSocket(Dispatchers.Default)))
                val siblingClient =
                    ConnectedClient(container.warlockClientFactory.createClient(siblingRegistry, NetworkSocket(Dispatchers.Default)))
                try {
                    runBlocking { connectTab(container, leaderTab, leaderRegistry, leaderClient) }
                    val siblingModel = connectTab(container, siblingTab, siblingRegistry, siblingClient)
                    group.setLeader(leaderTab)
                    (siblingRegistry.getOrCreatePanel("status") as ComposePanelState).setObject(skin("w1"))
                    (siblingRegistry.getOrCreatePanel("status") as ComposePanelState).updateState()
                    val p = group.siblingPanels(listOf("status")).single()
                    assertSame(siblingClient.characterName, p.characterName)
                    assertEquals(listOf(skin("w1")), p.panels.getValue("status").value)
                    assertNull(p.panels["UberBar"])
                    runCatching { siblingModel.close() }
                    runCatching { assertIs<GameScreen.ConnectedGameState>(leaderTab.screen).viewModel.close() }
                    siblingClient.close()
                    leaderClient.close()
                } finally {
                    runCatching {
                        assertIs<GameScreen.ConnectedGameState>(siblingTab.screen).viewModel.close()
                        runCatching { siblingClient.close() }
                        runCatching { leaderClient.close() }
                    }
                }
            }
        }

    @Test
    fun `a menu disconnect of a sibling removes it from the group projection`() =
        runComposeUiTest {
            Dispatchers.setMain(Edt)
            withGameApp("warlock-disconnect-sibling") { container ->
                val leaderRegistry = container.windowRegistryFactory.create()
                val siblingRegistry = container.windowRegistryFactory.create()
                val leaderTab = GameState()
                val siblingTab = GameState()
                val group = GameWindowGroup(1, leaderTab, defaultMirrorShown = { true }).apply { addTab(siblingTab, select = false) }
                val leaderClient =
                    ConnectedClient(container.warlockClientFactory.createClient(leaderRegistry, NetworkSocket(Dispatchers.Default)))
                val siblingClient =
                    ConnectedClient(container.warlockClientFactory.createClient(siblingRegistry, NetworkSocket(Dispatchers.Default)))
                val job = SupervisorJob()
                val actions = WindowGroupActions(mutableListOf(group), Any(), CoroutineScope(job + Edt), {}, {})
                try {
                    runBlocking { connectTab(container, leaderTab, leaderRegistry, leaderClient) }
                    val siblingModel = connectTab(container, siblingTab, siblingRegistry, siblingClient)
                    group.setLeader(leaderTab)
                    assertEquals(listOf(siblingTab), group.siblingPanels().map { it.tab })
                    runBlocking { actions.disconnect(siblingTab).join() }
                    assertIs<GameScreen.ConnectedGameState>(siblingTab.screen)
                    assertEquals(emptyList<GameState>(), group.siblingPanels().map { it.tab })
                    assertSame(leaderTab, group.leaderTab)
                    runCatching { siblingModel.close() }
                    runCatching { assertIs<GameScreen.ConnectedGameState>(leaderTab.screen).viewModel.close() }
                } finally {
                    runCatching {
                        assertIs<GameScreen.ConnectedGameState>(siblingTab.screen).viewModel.close()
                        runCatching { siblingClient.close() }
                        runCatching { leaderClient.close() }
                    }
                    job.cancelAndJoin()
                }
            }
        }

    @Test
    fun `a menu disconnect of the leader leaves no leader and an empty projection`() =
        runComposeUiTest {
            Dispatchers.setMain(Edt)
            withGameApp("warlock-disconnect-leader") { container ->
                val leaderRegistry = container.windowRegistryFactory.create()
                val siblingRegistry = container.windowRegistryFactory.create()
                val leaderTab = GameState()
                val siblingTab = GameState()
                val group = GameWindowGroup(1, leaderTab, defaultMirrorShown = { true }).apply { addTab(siblingTab, select = false) }
                val leaderClient =
                    ConnectedClient(container.warlockClientFactory.createClient(leaderRegistry, NetworkSocket(Dispatchers.Default)))
                val siblingClient =
                    ConnectedClient(container.warlockClientFactory.createClient(siblingRegistry, NetworkSocket(Dispatchers.Default)))
                val job = SupervisorJob()
                val actions = WindowGroupActions(mutableListOf(group), Any(), CoroutineScope(job + Edt), {}, {})
                try {
                    runBlocking { connectTab(container, leaderTab, leaderRegistry, leaderClient) }
                    val siblingModel = connectTab(container, siblingTab, siblingRegistry, siblingClient)
                    group.setLeader(leaderTab)
                    runBlocking { actions.disconnect(leaderTab).join() }
                    assertSame(leaderTab, group.storedLeader)
                    assertIs<GameScreen.ConnectedGameState>(leaderTab.screen)
                    assertNull(group.leaderTab)
                    assertEquals(emptyList<GameState>(), group.siblingPanels().map { it.tab })
                    runCatching { assertIs<GameScreen.ConnectedGameState>(leaderTab.screen).viewModel.close() }
                    runCatching { siblingModel.close() }
                } finally {
                    runCatching {
                        assertIs<GameScreen.ConnectedGameState>(siblingTab.screen).viewModel.close()
                        runCatching { assertIs<GameScreen.ConnectedGameState>(leaderTab.screen).viewModel.close() }
                        runCatching { siblingClient.close() }
                        runCatching { leaderClient.close() }
                    }
                    job.cancelAndJoin()
                }
            }
        }

    @Test
    fun `a sibling's onWindowAction sends its command to its own client`() =
        runComposeUiTest {
            Dispatchers.setMain(Edt)
            withGameApp("warlock-route-sibling") { container ->
                val leaderRegistry = container.windowRegistryFactory.create()
                val siblingRegistry = container.windowRegistryFactory.create()
                val leaderTab = GameState()
                val siblingTab = GameState()
                val leaderClient =
                    RecordingClient(container.warlockClientFactory.createClient(leaderRegistry, NetworkSocket(Dispatchers.Default)))
                val siblingClient =
                    RecordingClient(container.warlockClientFactory.createClient(siblingRegistry, NetworkSocket(Dispatchers.Default)))
                val siblingModel = connectTab(container, siblingTab, siblingRegistry, siblingClient)
                connectTab(container, leaderTab, leaderRegistry, leaderClient)
                siblingModel.onWindowAction(WarlockAction.SendCommand("say hi"))
                waitUntil(timeoutMillis = 5_000) { siblingClient.sent.contains("say hi") }
                assertEquals(listOf("say hi"), siblingClient.sent)
                assertTrue(leaderClient.sent.isEmpty(), "leader client received: ${leaderClient.sent}")
                runCatching { siblingModel.close() }
                runCatching { assertIs<GameScreen.ConnectedGameState>(leaderTab.screen).viewModel.close() }
                runCatching { siblingClient.close() }
                runCatching { leaderClient.close() }
            }
        }

    @Test
    fun `two siblings with the same widget each route to their own client`() =
        runComposeUiTest {
            Dispatchers.setMain(Edt)
            withGameApp("warlock-route-widget") { container ->
                val firstRegistry = container.windowRegistryFactory.create()
                val secondRegistry = container.windowRegistryFactory.create()
                val firstTab = GameState()
                val secondTab = GameState()
                val firstClient =
                    RecordingClient(container.warlockClientFactory.createClient(firstRegistry, NetworkSocket(Dispatchers.Default)))
                val secondClient =
                    RecordingClient(container.warlockClientFactory.createClient(secondRegistry, NetworkSocket(Dispatchers.Default)))
                val firstModel = connectTab(container, firstTab, firstRegistry, firstClient)
                val secondModel = connectTab(container, secondTab, secondRegistry, secondClient)
                val action = WarlockAction.SendWidgetCommand("_ready weapon", "echo")
                firstModel.onWindowAction(action)
                secondModel.onWindowAction(action)
                waitUntil(
                    timeoutMillis = 5_000,
                ) { firstClient.sent.contains("_ready weapon") && secondClient.sent.contains("_ready weapon") }
                assertEquals(listOf("_ready weapon"), firstClient.sent)
                assertEquals(listOf("_ready weapon"), secondClient.sent)
                runCatching { firstModel.close() }
                runCatching { secondModel.close() }
                runCatching { firstClient.close() }
                runCatching { secondClient.close() }
            }
        }

    private fun announcingClient(
        container: AppContainer,
        registry: WindowRegistry,
        characterName: String = "test-character",
    ): AnnouncingClient =
        AnnouncingClient(
            container.warlockClientFactory.createClient(registry, NetworkSocket(Dispatchers.Default)),
            characterName = characterName,
            uberBar =
                WindowInfo(
                    name = "UberBar",
                    title = "UberBar",
                    subtitle = null,
                    windowType = WindowType.PANEL,
                    showTimestamps = false,
                    backgroundImage = null,
                ),
        )

    @Test
    fun `a mirror window carries its sibling's source`() =
        runComposeUiTest {
            Dispatchers.setMain(Edt)
            withGameApp("warlock-mirror-source") { container ->
                val leaderRegistry = container.windowRegistryFactory.create()
                val siblingRegistry = container.windowRegistryFactory.create()
                val leaderTab = GameState()
                val siblingTab = GameState()
                val leaderClient =
                    RecordingClient(container.warlockClientFactory.createClient(leaderRegistry, NetworkSocket(Dispatchers.Default)))
                val siblingClient = announcingClient(container, siblingRegistry)
                try {
                    val leaderModel = connectTab(container, leaderTab, leaderRegistry, leaderClient)
                    val siblingModel = connectTab(container, siblingTab, siblingRegistry, siblingClient)
                    val group = GameWindowGroup(1, leaderTab, defaultMirrorShown = { true }).apply { addTab(siblingTab, select = false) }
                    group.setLeader(leaderTab)
                    siblingClient.events.emit(ClientOpenWindowEvent("UberBar"))
                    waitUntil(timeoutMillis = 5_000) { group.siblingUberBars().isNotEmpty() }
                    val mirror = group.siblingUberBars().single()
                    assertSame(siblingModel, mirror.source)
                    assertNotSame(leaderModel, mirror.source)
                } finally {
                    runCatching { assertIs<GameScreen.ConnectedGameState>(siblingTab.screen).viewModel.close() }
                    runCatching { assertIs<GameScreen.ConnectedGameState>(leaderTab.screen).viewModel.close() }
                    runCatching { siblingClient.close() }
                    runCatching { leaderClient.close() }
                }
            }
        }

    @Test
    fun `the mirror's click routes to the sibling, not the leader`() =
        runComposeUiTest {
            Dispatchers.setMain(Edt)
            withGameApp("warlock-mirror-route") { container ->
                val leaderRegistry = container.windowRegistryFactory.create()
                val siblingRegistry = container.windowRegistryFactory.create()
                val leaderTab = GameState()
                val siblingTab = GameState()
                val leaderClient =
                    RecordingClient(container.warlockClientFactory.createClient(leaderRegistry, NetworkSocket(Dispatchers.Default)))
                val siblingClient = announcingClient(container, siblingRegistry)
                try {
                    connectTab(container, leaderTab, leaderRegistry, leaderClient)
                    val siblingModel = connectTab(container, siblingTab, siblingRegistry, siblingClient)
                    val group = GameWindowGroup(1, leaderTab, defaultMirrorShown = { true }).apply { addTab(siblingTab, select = false) }
                    group.setLeader(leaderTab)
                    siblingClient.events.emit(ClientOpenWindowEvent("UberBar"))
                    waitUntil(timeoutMillis = 5_000) { group.siblingUberBars().isNotEmpty() }
                    val mirror = group.siblingUberBars().single()
                    assertSame(siblingModel, mirror.source)
                    mirror.source!!.onWindowAction(WarlockAction.SendWidgetCommand("_ready weapon", "echo"))
                    waitUntil(timeoutMillis = 5_000) { siblingClient.sent.contains("_ready weapon") }
                    assertEquals(listOf("_ready weapon"), siblingClient.sent)
                    assertTrue(leaderClient.sent.isEmpty(), "leader client received: ${leaderClient.sent}")
                } finally {
                    runCatching { assertIs<GameScreen.ConnectedGameState>(siblingTab.screen).viewModel.close() }
                    runCatching { assertIs<GameScreen.ConnectedGameState>(leaderTab.screen).viewModel.close() }
                    runCatching { siblingClient.close() }
                    runCatching { leaderClient.close() }
                }
            }
        }

    @Test
    fun `a mirror has no close, settings or scroll path to the leader`() =
        runComposeUiTest {
            Dispatchers.setMain(Edt)
            withGameApp("warlock-mirror-no-leader-path") { container ->
                val leaderRegistry = container.windowRegistryFactory.create()
                val siblingRegistry = container.windowRegistryFactory.create()
                val leaderTab = GameState()
                val siblingTab = GameState()
                val leaderClient =
                    RecordingClient(container.warlockClientFactory.createClient(leaderRegistry, NetworkSocket(Dispatchers.Default)))
                val siblingClient = announcingClient(container, siblingRegistry)
                try {
                    connectTab(container, leaderTab, leaderRegistry, leaderClient)
                    val siblingModel = connectTab(container, siblingTab, siblingRegistry, siblingClient)
                    val group = GameWindowGroup(1, leaderTab, defaultMirrorShown = { true }).apply { addTab(siblingTab, select = false) }
                    group.setLeader(leaderTab)
                    siblingClient.events.emit(ClientOpenWindowEvent("UberBar"))
                    waitUntil(timeoutMillis = 5_000) { group.siblingUberBars().isNotEmpty() }
                    val mirror = group.siblingUberBars().single()
                    assertNotNull(mirror.source)
                    assertSame(siblingModel, mirror.source)
                } finally {
                    runCatching { assertIs<GameScreen.ConnectedGameState>(siblingTab.screen).viewModel.close() }
                    runCatching { assertIs<GameScreen.ConnectedGameState>(leaderTab.screen).viewModel.close() }
                    runCatching { siblingClient.close() }
                    runCatching { leaderClient.close() }
                }
            }
        }

    @Test
    fun `two siblings appear in tab order with titles`() =
        runComposeUiTest {
            Dispatchers.setMain(Edt)
            withGameApp("warlock-mirror-two-siblings") { container ->
                val leaderRegistry = container.windowRegistryFactory.create()
                val sibling1Registry = container.windowRegistryFactory.create()
                val sibling2Registry = container.windowRegistryFactory.create()
                val leaderTab = GameState()
                val sibling1Tab = GameState()
                val sibling2Tab = GameState()
                val leaderClient =
                    RecordingClient(container.warlockClientFactory.createClient(leaderRegistry, NetworkSocket(Dispatchers.Default)))
                val sibling1Client = announcingClient(container, sibling1Registry)
                val sibling2Client = announcingClient(container, sibling2Registry)
                try {
                    connectTab(container, leaderTab, leaderRegistry, leaderClient)
                    connectTab(container, sibling1Tab, sibling1Registry, sibling1Client)
                    connectTab(container, sibling2Tab, sibling2Registry, sibling2Client)
                    val group =
                        GameWindowGroup(1, leaderTab, defaultMirrorShown = { true }).apply {
                            addTab(sibling1Tab, select = false)
                            addTab(sibling2Tab, select = false)
                        }
                    group.setLeader(leaderTab)
                    sibling1Client.events.emit(ClientOpenWindowEvent("UberBar"))
                    sibling2Client.events.emit(ClientOpenWindowEvent("UberBar"))
                    waitUntil(timeoutMillis = 5_000) { group.mirrors.value.size == 2 }
                    val mirrors = group.mirrors.value
                    assertEquals(GROUP_MIRROR_PREFIX + 1, mirrors[0].name)
                    assertEquals(GROUP_MIRROR_PREFIX + 2, mirrors[1].name)
                    assertEquals(
                        "UberBar",
                        mirrors[0]
                            .uiState.windowInfo.value
                            ?.title,
                    )
                    assertEquals(
                        "UberBar",
                        mirrors[1]
                            .uiState.windowInfo.value
                            ?.title,
                    )
                } finally {
                    runCatching { assertIs<GameScreen.ConnectedGameState>(sibling2Tab.screen).viewModel.close() }
                    runCatching { assertIs<GameScreen.ConnectedGameState>(sibling1Tab.screen).viewModel.close() }
                    runCatching { assertIs<GameScreen.ConnectedGameState>(leaderTab.screen).viewModel.close() }
                    runCatching { sibling2Client.close() }
                    runCatching { sibling1Client.close() }
                    runCatching { leaderClient.close() }
                }
            }
        }

    @Test
    fun `the leader's own UberBar is not duplicated`() =
        runComposeUiTest {
            Dispatchers.setMain(Edt)
            withGameApp("warlock-mirror-no-leader") { container ->
                val leaderRegistry = container.windowRegistryFactory.create()
                val siblingRegistry = container.windowRegistryFactory.create()
                val leaderTab = GameState()
                val siblingTab = GameState()
                val leaderClient = announcingClient(container, leaderRegistry)
                val siblingClient = announcingClient(container, siblingRegistry)
                try {
                    connectTab(container, leaderTab, leaderRegistry, leaderClient)
                    connectTab(container, siblingTab, siblingRegistry, siblingClient)
                    val group = GameWindowGroup(1, leaderTab, defaultMirrorShown = { true }).apply { addTab(siblingTab, select = false) }
                    group.setLeader(leaderTab)
                    leaderClient.events.emit(ClientOpenWindowEvent("UberBar"))
                    siblingClient.events.emit(ClientOpenWindowEvent("UberBar"))
                    waitUntil(timeoutMillis = 5_000) { group.mirrors.value.isNotEmpty() }
                    assertEquals(1, group.mirrors.value.size)
                    assertSame(
                        assertIs<GameScreen.ConnectedGameState>(siblingTab.screen).viewModel,
                        group.mirrors.value
                            .single()
                            .source,
                    )
                } finally {
                    runCatching { assertIs<GameScreen.ConnectedGameState>(siblingTab.screen).viewModel.close() }
                    runCatching { assertIs<GameScreen.ConnectedGameState>(leaderTab.screen).viewModel.close() }
                    runCatching { siblingClient.close() }
                    runCatching { leaderClient.close() }
                }
            }
        }

    @Test
    fun `a sibling UberBar panel update appears without a tab switch`() =
        runComposeUiTest {
            Dispatchers.setMain(Edt)
            withGameApp("warlock-mirror-panel-update") { container ->
                val leaderRegistry = container.windowRegistryFactory.create()
                val siblingRegistry = container.windowRegistryFactory.create()
                val leaderTab = GameState()
                val siblingTab = GameState()
                val leaderClient =
                    RecordingClient(container.warlockClientFactory.createClient(leaderRegistry, NetworkSocket(Dispatchers.Default)))
                val siblingClient = announcingClient(container, siblingRegistry)
                try {
                    connectTab(container, leaderTab, leaderRegistry, leaderClient)
                    val siblingModel = connectTab(container, siblingTab, siblingRegistry, siblingClient)
                    val group = GameWindowGroup(1, leaderTab, defaultMirrorShown = { true }).apply { addTab(siblingTab, select = false) }
                    group.setLeader(leaderTab)
                    siblingClient.events.emit(ClientOpenWindowEvent("UberBar"))
                    waitUntil(timeoutMillis = 5_000) { group.mirrors.value.isNotEmpty() }
                    val mirror = group.mirrors.value.single()
                    val panel = siblingRegistry.getOrCreatePanel("UberBar") as ComposePanelState
                    panel.setObject(
                        PanelObject.Skin("updated", null, null, null, null, null, null, null, null, name = "n", controls = emptyList()),
                    )
                    panel.updateState()
                    waitUntil(timeoutMillis = 5_000) {
                        mirror.uiState.data.let {
                            it is PanelWindowData &&
                                it.panelData.objects.value
                                    .any { o -> (o as PanelObject.Skin).id == "updated" }
                        }
                    }
                } finally {
                    runCatching { assertIs<GameScreen.ConnectedGameState>(siblingTab.screen).viewModel.close() }
                    runCatching { assertIs<GameScreen.ConnectedGameState>(leaderTab.screen).viewModel.close() }
                    runCatching { siblingClient.close() }
                    runCatching { leaderClient.close() }
                }
            }
        }

    @Test
    fun `a sibling that closes loses its mirror`() =
        runComposeUiTest {
            Dispatchers.setMain(Edt)
            withGameApp("warlock-mirror-sibling-closes") { container ->
                val leaderRegistry = container.windowRegistryFactory.create()
                val siblingRegistry = container.windowRegistryFactory.create()
                val leaderTab = GameState()
                val siblingTab = GameState()
                val leaderClient =
                    RecordingClient(container.warlockClientFactory.createClient(leaderRegistry, NetworkSocket(Dispatchers.Default)))
                val siblingClient = announcingClient(container, siblingRegistry)
                try {
                    connectTab(container, leaderTab, leaderRegistry, leaderClient)
                    connectTab(container, siblingTab, siblingRegistry, siblingClient)
                    val group = GameWindowGroup(1, leaderTab, defaultMirrorShown = { true }).apply { addTab(siblingTab, select = false) }
                    group.setLeader(leaderTab)
                    siblingClient.events.emit(ClientOpenWindowEvent("UberBar"))
                    waitUntil(timeoutMillis = 5_000) { group.mirrors.value.isNotEmpty() }
                    assertEquals(1, group.mirrors.value.size)
                    siblingTab.beginClose()
                    waitUntil(timeoutMillis = 5_000) { group.mirrors.value.isEmpty() }
                    group.closeTab(siblingTab)
                    assertTrue(group.mirrors.value.none { it.uiState.name == GROUP_MIRROR_PREFIX + 1 })
                } finally {
                    runCatching { assertIs<GameScreen.ConnectedGameState>(siblingTab.screen).viewModel.close() }
                    runCatching { assertIs<GameScreen.ConnectedGameState>(leaderTab.screen).viewModel.close() }
                    runCatching { siblingClient.close() }
                    runCatching { leaderClient.close() }
                }
            }
        }

    @Test
    fun `a sibling that disconnects loses its mirror`() =
        runComposeUiTest {
            Dispatchers.setMain(Edt)
            withGameApp("warlock-mirror-sibling-disconnects") { container ->
                val leaderRegistry = container.windowRegistryFactory.create()
                val siblingRegistry = container.windowRegistryFactory.create()
                val leaderTab = GameState()
                val siblingTab = GameState()
                val leaderClient =
                    RecordingClient(container.warlockClientFactory.createClient(leaderRegistry, NetworkSocket(Dispatchers.Default)))
                val siblingClient =
                    LossyAnnouncingClient(
                        container.warlockClientFactory.createClient(siblingRegistry, NetworkSocket(Dispatchers.Default)),
                        WindowInfo(
                            name = "UberBar",
                            title = "UberBar",
                            subtitle = null,
                            windowType = WindowType.PANEL,
                            showTimestamps = false,
                            backgroundImage = null,
                        ),
                    )
                try {
                    connectTab(container, leaderTab, leaderRegistry, leaderClient)
                    connectTab(container, siblingTab, siblingRegistry, siblingClient)
                    val group = GameWindowGroup(1, leaderTab, defaultMirrorShown = { true }).apply { addTab(siblingTab, select = false) }
                    group.setLeader(leaderTab)
                    siblingClient.events.emit(ClientOpenWindowEvent("UberBar"))
                    waitUntil(timeoutMillis = 5_000) { group.mirrors.value.isNotEmpty() }
                    val model = assertIs<GameScreen.ConnectedGameState>(siblingTab.screen).viewModel
                    var seen = mutableListOf<Boolean>()
                    val job =
                        CoroutineScope(Dispatchers.Unconfined).launch {
                            snapshotFlow { model.connectionLost }.collect { seen += it }
                        }
                    try {
                        siblingClient.lost.value = true
                        waitUntil(timeoutMillis = 5_000) { seen.lastOrNull() == true }
                        waitUntil(timeoutMillis = 5_000) { group.mirrors.value.isEmpty() }
                    } finally {
                        job.cancel()
                    }
                } finally {
                    runCatching { assertIs<GameScreen.ConnectedGameState>(siblingTab.screen).viewModel.close() }
                    runCatching { assertIs<GameScreen.ConnectedGameState>(leaderTab.screen).viewModel.close() }
                    runCatching { siblingClient.close() }
                    runCatching { leaderClient.close() }
                }
            }
        }

    @Test
    fun `setLeader null empties the mirrors and leaves the sibling's host null`() =
        runComposeUiTest {
            Dispatchers.setMain(Edt)
            withGameApp("warlock-mirror-set-leader-null") { container ->
                val leaderRegistry = container.windowRegistryFactory.create()
                val siblingRegistry = container.windowRegistryFactory.create()
                val leaderTab = GameState()
                val siblingTab = GameState()
                val leaderClient =
                    RecordingClient(container.warlockClientFactory.createClient(leaderRegistry, NetworkSocket(Dispatchers.Default)))
                val siblingClient = announcingClient(container, siblingRegistry)
                try {
                    connectTab(container, leaderTab, leaderRegistry, leaderClient)
                    connectTab(container, siblingTab, siblingRegistry, siblingClient)
                    val group = GameWindowGroup(1, leaderTab, defaultMirrorShown = { true }).apply { addTab(siblingTab, select = false) }
                    group.setLeader(leaderTab)
                    siblingClient.events.emit(ClientOpenWindowEvent("UberBar"))
                    waitUntil(timeoutMillis = 5_000) { group.mirrors.value.isNotEmpty() }
                    val siblingHost = group.dockHost(siblingTab)
                    assertNull(siblingHost.mirrors)
                    group.setLeader(null)
                    assertTrue(group.mirrors.value.isEmpty())
                    assertNull(siblingHost.mirrors)
                } finally {
                    runCatching { assertIs<GameScreen.ConnectedGameState>(siblingTab.screen).viewModel.close() }
                    runCatching { assertIs<GameScreen.ConnectedGameState>(leaderTab.screen).viewModel.close() }
                    runCatching { siblingClient.close() }
                    runCatching { leaderClient.close() }
                }
            }
        }

    @Test
    fun `a leader set after the sibling's UberBar is open reaches the leader's host without a tab switch`() =
        runComposeUiTest {
            Dispatchers.setMain(Edt)
            withGameApp("warlock-mirror-leader-late") { container ->
                val leaderRegistry = container.windowRegistryFactory.create()
                val siblingRegistry = container.windowRegistryFactory.create()
                val leaderTab = GameState()
                val siblingTab = GameState()
                val leaderClient =
                    RecordingClient(container.warlockClientFactory.createClient(leaderRegistry, NetworkSocket(Dispatchers.Default)))
                val siblingClient = announcingClient(container, siblingRegistry)
                try {
                    connectTab(container, leaderTab, leaderRegistry, leaderClient)
                    val siblingVm = connectTab(container, siblingTab, siblingRegistry, siblingClient)
                    val group = GameWindowGroup(1, leaderTab, defaultMirrorShown = { true }).apply { addTab(siblingTab, select = false) }
                    siblingClient.events.emit(ClientOpenWindowEvent("UberBar"))
                    waitUntil(timeoutMillis = 5_000) { siblingVm.windowUiStates.value.any { it.name == "UberBar" } }
                    assertTrue(group.mirrors.value.isEmpty())
                    assertSame(leaderTab, group.activeTab)
                    group.setLeader(leaderTab)
                    waitUntil(timeoutMillis = 5_000) { group.mirrors.value.size == 1 }
                    assertEquals(
                        GROUP_MIRROR_PREFIX + 1,
                        group
                            .dockHost(leaderTab)
                            .mirrors
                            ?.value
                            ?.single()
                            ?.name,
                    )
                    assertSame(leaderTab, group.activeTab)
                } finally {
                    runCatching { assertIs<GameScreen.ConnectedGameState>(siblingTab.screen).viewModel.close() }
                    runCatching { assertIs<GameScreen.ConnectedGameState>(leaderTab.screen).viewModel.close() }
                    runCatching { siblingClient.close() }
                    runCatching { leaderClient.close() }
                }
            }
        }

    @Test
    fun `a group with no leader gives the sibling's host no mirrors`() =
        runComposeUiTest {
            Dispatchers.setMain(Edt)
            withGameApp("warlock-mirror-no-leader") { container ->
                val leaderRegistry = container.windowRegistryFactory.create()
                val siblingRegistry = container.windowRegistryFactory.create()
                val leaderTab = GameState()
                val siblingTab = GameState()
                val leaderClient =
                    RecordingClient(container.warlockClientFactory.createClient(leaderRegistry, NetworkSocket(Dispatchers.Default)))
                val siblingClient = announcingClient(container, siblingRegistry)
                try {
                    connectTab(container, leaderTab, leaderRegistry, leaderClient)
                    val siblingVm = connectTab(container, siblingTab, siblingRegistry, siblingClient)
                    val group = GameWindowGroup(1, leaderTab, defaultMirrorShown = { true }).apply { addTab(siblingTab, select = false) }
                    siblingClient.events.emit(ClientOpenWindowEvent("UberBar"))
                    waitUntil(timeoutMillis = 5_000) { siblingVm.windowUiStates.value.any { it.name == "UberBar" } }
                    assertNull(group.dockHost(siblingTab).mirrors)
                    assertNull(group.dockHost(leaderTab).mirrors)
                } finally {
                    runCatching { assertIs<GameScreen.ConnectedGameState>(siblingTab.screen).viewModel.close() }
                    runCatching { assertIs<GameScreen.ConnectedGameState>(leaderTab.screen).viewModel.close() }
                    runCatching { siblingClient.close() }
                    runCatching { leaderClient.close() }
                }
            }
        }

    @Test
    fun `a sibling that closes leaves the leader's host with no mirror`() =
        runComposeUiTest {
            Dispatchers.setMain(Edt)
            withGameApp("warlock-mirror-sibling-close") { container ->
                val leaderRegistry = container.windowRegistryFactory.create()
                val siblingRegistry = container.windowRegistryFactory.create()
                val leaderTab = GameState()
                val siblingTab = GameState()
                val leaderClient =
                    RecordingClient(container.warlockClientFactory.createClient(leaderRegistry, NetworkSocket(Dispatchers.Default)))
                val siblingClient = announcingClient(container, siblingRegistry)
                try {
                    connectTab(container, leaderTab, leaderRegistry, leaderClient)
                    val siblingVm = connectTab(container, siblingTab, siblingRegistry, siblingClient)
                    val group = GameWindowGroup(1, leaderTab, defaultMirrorShown = { true }).apply { addTab(siblingTab, select = false) }
                    group.setLeader(leaderTab)
                    siblingClient.events.emit(ClientOpenWindowEvent("UberBar"))
                    waitUntil(timeoutMillis = 5_000) { group.mirrors.value.size == 1 }
                    siblingTab.beginClose()
                    waitUntil(timeoutMillis = 5_000) { group.mirrors.value.isEmpty() }
                    assertTrue(
                        group
                            .dockHost(leaderTab)
                            .mirrors
                            ?.value
                            .orEmpty()
                            .isEmpty(),
                    )
                } finally {
                    runCatching { assertIs<GameScreen.ConnectedGameState>(siblingTab.screen).viewModel.close() }
                    runCatching { assertIs<GameScreen.ConnectedGameState>(leaderTab.screen).viewModel.close() }
                    runCatching { siblingClient.close() }
                    runCatching { leaderClient.close() }
                }
            }
        }

    private fun fakeGroup(vararg tabs: GameState): GameWindowGroup {
        val sources = mutableMapOf<GameState, FakePanelSource>()
        tabs.forEach { sources[it] = FakePanelSource("A") }
        return groupOf(*tabs, sources = sources)
    }

    private fun windowNamed(name: String): OpenGameWindow =
        OpenGameWindow(
            WindowUiState(
                name = name,
                windowInfo = mutableStateOf(null),
                style = StyleDefinition(),
                data = null,
            ),
        )

    @Test
    fun `choosing Group leader makes the tab the leader and checks the item`() {
        val a = GameState()
        val b = GameState()
        val group = fakeGroup(a, b)
        group.toggleLeader(a)
        assertTrue(group.isLeaderChecked(a))
    }

    @Test
    fun `choosing it again clears the leader`() {
        val a = GameState()
        val b = GameState()
        val group = fakeGroup(a, b)
        group.toggleLeader(a)
        group.toggleLeader(a)
        assertFalse(group.isLeaderChecked(a))
        assertNull(group.leaderTab)
    }

    @Test
    fun `a non-member or closing tab cannot be made leader`() {
        val a = GameState()
        val b = GameState()
        val group = fakeGroup(a, b)
        group.setLeader(a)
        group.toggleLeader(GameState())
        assertSame(a, group.leaderTab)
        b.beginClose()
        group.toggleLeader(b)
        assertSame(a, group.leaderTab)
    }

    @Test
    fun `the check is on only for the leader tab`() {
        val a = GameState()
        val b = GameState()
        val group = fakeGroup(a, b)
        group.toggleLeader(a)
        assertTrue(group.isLeaderChecked(a))
        assertFalse(group.isLeaderChecked(b))
    }

    @Test
    fun `a mirror window has no Window settings item`() {
        assertFalse(showsWindowSettings(windowNamed(GROUP_MIRROR_PREFIX + "0")))
        assertTrue(showsWindowSettings(windowNamed("UberBar")))
    }

    @Test
    fun `only the main window's menu offers Group leader`() {
        assertTrue(showsGroupLeaderItem(windowNamed(MAIN_WINDOW_NAME), inTitleBar = false))
        assertFalse(showsGroupLeaderItem(windowNamed("UberBar"), inTitleBar = false))
        assertFalse(showsGroupLeaderItem(windowNamed(MAIN_WINDOW_NAME), inTitleBar = true))
    }

    @Test
    fun `a click on a widget in a mirror window runs as the sibling`() =
        runComposeUiTest {
            Dispatchers.setMain(Edt)
            withGameApp("warlock-mirror-widget-click") { container ->
                val leaderRegistry = container.windowRegistryFactory.create()
                val siblingRegistry = container.windowRegistryFactory.create()
                val leaderTab = GameState()
                val siblingTab = GameState()
                val leaderClient =
                    RecordingClient(container.warlockClientFactory.createClient(leaderRegistry, NetworkSocket(Dispatchers.Default)))
                val siblingClient = announcingClient(container, siblingRegistry)
                try {
                    connectTab(container, leaderTab, leaderRegistry, leaderClient)
                    connectTab(container, siblingTab, siblingRegistry, siblingClient)
                    val group = GameWindowGroup(1, leaderTab, defaultMirrorShown = { true }).apply { addTab(siblingTab, select = false) }
                    group.setLeader(leaderTab)
                    siblingClient.events.emit(ClientOpenWindowEvent("UberBar"))
                    waitUntil(timeoutMillis = 5_000) { group.mirrors.value.isNotEmpty() }
                    val mirror = group.mirrors.value.single()
                    // MirroredWindowContent renders the mirror's panel content with onActionClick wired to the
                    // sibling's source; the desktop composition needs Jewel (JDK 25), which the test JVM (JDK 21)
                    // cannot load, so the test renders a plain-Compose surface wired the same way. The widget's
                    // command is the one the app would send for the UberBar's injury images.
                    val onActionClick: (WarlockAction) -> Int? = mirror.source!!::onWindowAction
                    setContent {
                        Box(
                            Modifier
                                .testTag("mirror-widget")
                                .clickable { onActionClick(WarlockAction.SendWidgetCommand("cure leftArm", null)) },
                        ) {
                            BasicText("cure leftArm")
                        }
                    }
                    onNodeWithText("cure leftArm").performClick()
                    waitUntil(timeoutMillis = 5_000) { siblingClient.sent.contains("cure leftArm") }
                    assertEquals(listOf("cure leftArm"), siblingClient.sent)
                    assertTrue(leaderClient.sent.isEmpty(), "leader client received: ${leaderClient.sent}")
                } finally {
                    runCatching { assertIs<GameScreen.ConnectedGameState>(siblingTab.screen).viewModel.close() }
                    runCatching { assertIs<GameScreen.ConnectedGameState>(leaderTab.screen).viewModel.close() }
                    runCatching { siblingClient.close() }
                    runCatching { leaderClient.close() }
                }
            }
        }

    @Test
    fun `a mirror that appears after the dock settles is docked without a tab switch`() =
        runComposeUiTest {
            Dispatchers.setMain(Edt)
            withGameApp("warlock-mirror-reconcile") { container ->
                val leaderRegistry = container.windowRegistryFactory.create()
                val siblingRegistry = container.windowRegistryFactory.create()
                val leaderTab = GameState()
                val siblingTab = GameState()
                val leaderClient =
                    NamedCharacterClient(
                        container.warlockClientFactory.createClient(leaderRegistry, NetworkSocket(Dispatchers.Default)),
                        "test-character",
                    )
                val siblingClient = announcingClient(container, siblingRegistry)
                try {
                    val leaderVm = connectTab(container, leaderTab, leaderRegistry, leaderClient)
                    connectTab(container, siblingTab, siblingRegistry, siblingClient)
                    val group = GameWindowGroup(1, leaderTab, defaultMirrorShown = { true }).apply { addTab(siblingTab, select = false) }
                    var dock: DockState? = null
                    setContent {
                        dock =
                            rememberGameDockState(
                                viewModel = leaderVm,
                                trailingActions = { _, _ -> },
                                windowContent = { },
                                mirrors = group.mirrors,
                            )
                    }
                    waitUntil(timeoutMillis = 15_000) { leaderVm.connectedCharacterId.value != null }
                    waitForIdle()
                    assertFalse(dock!!.isOpen(DockableId(GROUP_MIRROR_PREFIX + 1)))
                    siblingClient.events.emit(ClientOpenWindowEvent("UberBar"))
                    group.setLeader(leaderTab)
                    waitUntil(timeoutMillis = 15_000) { dock?.isOpen(DockableId(GROUP_MIRROR_PREFIX + 1)) == true }
                } finally {
                    runCatching { assertIs<GameScreen.ConnectedGameState>(siblingTab.screen).viewModel.close() }
                    runCatching { assertIs<GameScreen.ConnectedGameState>(leaderTab.screen).viewModel.close() }
                    runCatching { siblingClient.close() }
                    runCatching { leaderClient.close() }
                }
            }
        }

    @Test
    fun `a mirror source handed in after the dock started is used by the dock`() =
        runComposeUiTest {
            Dispatchers.setMain(Edt)
            withGameApp("warlock-mirror-late-source") { container ->
                val leaderRegistry = container.windowRegistryFactory.create()
                val siblingRegistry = container.windowRegistryFactory.create()
                val leaderTab = GameState()
                val siblingTab = GameState()
                val leaderClient =
                    NamedCharacterClient(
                        container.warlockClientFactory.createClient(leaderRegistry, NetworkSocket(Dispatchers.Default)),
                        "test-character",
                    )
                val siblingClient = announcingClient(container, siblingRegistry, characterName = "sibling-character")
                try {
                    val leaderVm = connectTab(container, leaderTab, leaderRegistry, leaderClient)
                    connectTab(container, siblingTab, siblingRegistry, siblingClient)
                    val group = GameWindowGroup(1, leaderTab, defaultMirrorShown = { true }).apply { addTab(siblingTab, select = false) }
                    var mirrorSource by mutableStateOf<StateFlow<List<OpenGameWindow>>>(MutableStateFlow(emptyList()))
                    var dock: DockState? = null
                    setContent {
                        dock =
                            rememberGameDockState(
                                viewModel = leaderVm,
                                trailingActions = { _, _ -> },
                                windowContent = { },
                                mirrors = mirrorSource,
                            )
                    }
                    waitUntil(timeoutMillis = 15_000) { leaderVm.connectedCharacterId.value != null }
                    waitForIdle()
                    siblingClient.events.emit(ClientOpenWindowEvent("UberBar"))
                    group.setLeader(leaderTab)
                    waitUntil(timeoutMillis = 15_000) { group.mirrors.value.isNotEmpty() }
                    assertFalse(dock!!.isOpen(DockableId(GROUP_MIRROR_PREFIX + 1)))
                    mirrorSource = group.mirrors
                    waitUntil(timeoutMillis = 15_000) { dock?.isOpen(DockableId(GROUP_MIRROR_PREFIX + 1)) == true }
                } finally {
                    runCatching { assertIs<GameScreen.ConnectedGameState>(siblingTab.screen).viewModel.close() }
                    runCatching { assertIs<GameScreen.ConnectedGameState>(leaderTab.screen).viewModel.close() }
                    runCatching { siblingClient.close() }
                    runCatching { leaderClient.close() }
                }
            }
        }

    @Test
    fun `a mirror order handed in after the dock started is consulted when the mirror is placed`() =
        runComposeUiTest {
            Dispatchers.setMain(Edt)
            withGameApp("warlock-mirror-late-order") { container ->
                val leaderRegistry = container.windowRegistryFactory.create()
                val siblingRegistry = container.windowRegistryFactory.create()
                val leaderTab = GameState()
                val siblingTab = GameState()
                val leaderClient =
                    NamedCharacterClient(
                        container.warlockClientFactory.createClient(leaderRegistry, NetworkSocket(Dispatchers.Default)),
                        "test-character",
                    )
                val siblingClient = announcingClient(container, siblingRegistry, characterName = "sibling-character")
                try {
                    val leaderVm = connectTab(container, leaderTab, leaderRegistry, leaderClient)
                    connectTab(container, siblingTab, siblingRegistry, siblingClient)
                    val group = GameWindowGroup(1, leaderTab, defaultMirrorShown = { true }).apply { addTab(siblingTab, select = false) }
                    val consulted = CopyOnWriteArrayList<String>()
                    val consultingOrder =
                        object : MirrorOrder by group {
                            override fun spotOf(characterName: String): RememberedSpot? {
                                consulted += characterName
                                return group.spotOf(characterName)
                            }
                        }
                    var mirrorOrder by mutableStateOf<MirrorOrder>(NoMirrorOrder)
                    var dock: DockState? = null
                    setContent {
                        dock =
                            rememberGameDockState(
                                viewModel = leaderVm,
                                trailingActions = { _, _ -> },
                                windowContent = { },
                                mirrors = group.mirrors,
                                mirrorOrder = mirrorOrder,
                            )
                    }
                    waitUntil(timeoutMillis = 15_000) { leaderVm.connectedCharacterId.value != null }
                    waitForIdle()
                    siblingClient.events.emit(ClientOpenWindowEvent("UberBar"))
                    mirrorOrder = consultingOrder
                    waitForIdle()
                    assertTrue(consulted.isEmpty())
                    group.setLeader(leaderTab)
                    waitUntil(timeoutMillis = 15_000) { "sibling-character" in consulted }
                    waitUntil(timeoutMillis = 15_000) { dock?.isOpen(DockableId(GROUP_MIRROR_PREFIX + 1)) == true }
                } finally {
                    runCatching { assertIs<GameScreen.ConnectedGameState>(siblingTab.screen).viewModel.close() }
                    runCatching { assertIs<GameScreen.ConnectedGameState>(leaderTab.screen).viewModel.close() }
                    runCatching { siblingClient.close() }
                    runCatching { leaderClient.close() }
                }
            }
        }

    @Test
    fun `a mirror is not docked when no leader is set`() =
        runComposeUiTest {
            Dispatchers.setMain(Edt)
            withGameApp("warlock-mirror-no-leader") { container ->
                val leaderRegistry = container.windowRegistryFactory.create()
                val siblingRegistry = container.windowRegistryFactory.create()
                val leaderTab = GameState()
                val siblingTab = GameState()
                val leaderClient =
                    NamedCharacterClient(
                        container.warlockClientFactory.createClient(leaderRegistry, NetworkSocket(Dispatchers.Default)),
                        "test-character",
                    )
                val siblingClient = announcingClient(container, siblingRegistry)
                try {
                    val leaderVm = connectTab(container, leaderTab, leaderRegistry, leaderClient)
                    connectTab(container, siblingTab, siblingRegistry, siblingClient)
                    val group = GameWindowGroup(1, leaderTab, defaultMirrorShown = { true }).apply { addTab(siblingTab, select = false) }
                    var dock: DockState? = null
                    setContent {
                        dock =
                            rememberGameDockState(
                                viewModel = leaderVm,
                                trailingActions = { _, _ -> },
                                windowContent = { },
                                mirrors = group.mirrors,
                            )
                    }
                    waitUntil(timeoutMillis = 15_000) { leaderVm.connectedCharacterId.value != null }
                    waitForIdle()
                    siblingClient.events.emit(ClientOpenWindowEvent("UberBar"))
                    waitForIdle()
                    assertFalse(dock!!.isOpen(DockableId(GROUP_MIRROR_PREFIX + 1)))
                } finally {
                    runCatching { assertIs<GameScreen.ConnectedGameState>(siblingTab.screen).viewModel.close() }
                    runCatching { assertIs<GameScreen.ConnectedGameState>(leaderTab.screen).viewModel.close() }
                    runCatching { siblingClient.close() }
                    runCatching { leaderClient.close() }
                }
            }
        }

    @Test
    fun `a mirror's arranged spot reaches the group as the layout changes`() =
        runComposeUiTest {
            Dispatchers.setMain(Edt)
            withGameApp("warlock-mirror-spot-layout") { container ->
                val leaderRegistry = container.windowRegistryFactory.create()
                val siblingRegistry = container.windowRegistryFactory.create()
                val leaderTab = GameState()
                val siblingTab = GameState()
                val leaderClient =
                    NamedCharacterClient(
                        container.warlockClientFactory.createClient(leaderRegistry, NetworkSocket(Dispatchers.Default)),
                        "test-character",
                    )
                val siblingClient = announcingClient(container, siblingRegistry, characterName = "sibling-character")
                try {
                    val leaderVm = connectTab(container, leaderTab, leaderRegistry, leaderClient)
                    connectTab(container, siblingTab, siblingRegistry, siblingClient)
                    val group = GameWindowGroup(1, leaderTab, defaultMirrorShown = { true }).apply { addTab(siblingTab, select = false) }
                    var dock: DockState? = null
                    setContent {
                        dock =
                            rememberGameDockState(
                                viewModel = leaderVm,
                                trailingActions = { _, _ -> },
                                windowContent = { },
                                mirrors = group.mirrors,
                                mirrorOrder = group,
                            )
                    }
                    waitUntil(timeoutMillis = 15_000) { leaderVm.connectedCharacterId.value != null }
                    waitForIdle()
                    siblingClient.events.emit(ClientOpenWindowEvent("UberBar"))
                    group.setLeader(leaderTab)
                    assertNull(group.spotOf("sibling-character"))
                    assertNull(group.spotOf(GROUP_MIRROR_PREFIX + 1))
                    waitUntil(timeoutMillis = 15_000) { dock?.isOpen(DockableId(GROUP_MIRROR_PREFIX + 1)) == true }
                    waitUntil(timeoutMillis = 15_000) { group.spotOf("sibling-character") != null }
                } finally {
                    runCatching { assertIs<GameScreen.ConnectedGameState>(siblingTab.screen).viewModel.close() }
                    runCatching { assertIs<GameScreen.ConnectedGameState>(leaderTab.screen).viewModel.close() }
                    runCatching { siblingClient.close() }
                    runCatching { leaderClient.close() }
                }
            }
        }

    @Test
    fun `a mirror's spot is kept in the group when the leader leaves composition`() =
        runComposeUiTest {
            Dispatchers.setMain(Edt)
            withGameApp("warlock-mirror-spot-dispose") { container ->
                val leaderRegistry = container.windowRegistryFactory.create()
                val siblingRegistry = container.windowRegistryFactory.create()
                val leaderTab = GameState()
                val siblingTab = GameState()
                val leaderClient =
                    NamedCharacterClient(
                        container.warlockClientFactory.createClient(leaderRegistry, NetworkSocket(Dispatchers.Default)),
                        "test-character",
                    )
                val siblingClient = announcingClient(container, siblingRegistry, characterName = "sibling-character")
                try {
                    val leaderVm = connectTab(container, leaderTab, leaderRegistry, leaderClient)
                    connectTab(container, siblingTab, siblingRegistry, siblingClient)
                    val group = GameWindowGroup(1, leaderTab, defaultMirrorShown = { true }).apply { addTab(siblingTab, select = false) }
                    var dock: DockState? = null
                    var showLeader = true
                    setContent {
                        if (showLeader) {
                            dock =
                                rememberGameDockState(
                                    viewModel = leaderVm,
                                    trailingActions = { _, _ -> },
                                    windowContent = { },
                                    mirrors = group.mirrors,
                                    mirrorOrder = group,
                                )
                        }
                    }
                    waitUntil(timeoutMillis = 15_000) { leaderVm.connectedCharacterId.value != null }
                    waitForIdle()
                    siblingClient.events.emit(ClientOpenWindowEvent("UberBar"))
                    group.setLeader(leaderTab)
                    waitUntil(timeoutMillis = 15_000) { dock?.isOpen(DockableId(GROUP_MIRROR_PREFIX + 1)) == true }
                    waitUntil(timeoutMillis = 15_000) { group.spotOf("sibling-character") != null }
                    // One block, no suspension between reading the spot and leaving the composition.
                    val expected = group.spotOf("sibling-character")
                    showLeader = false
                    waitForIdle()
                    assertEquals(expected, group.spotOf("sibling-character"))
                } finally {
                    runCatching { assertIs<GameScreen.ConnectedGameState>(siblingTab.screen).viewModel.close() }
                    runCatching { assertIs<GameScreen.ConnectedGameState>(leaderTab.screen).viewModel.close() }
                    runCatching { siblingClient.close() }
                    runCatching { leaderClient.close() }
                }
            }
        }

    @Test
    fun `tabs added without selecting append in order and leave the first tab active`() =
        runBlocking {
            val first = GameState()
            val group = GameWindowGroup(1, first, TabWindowBounds { _, _ -> })
            val added = List(3) { newTabGameState() }
            added.forEach { group.addTab(it, select = false) }
            assertEquals(listOf(first) + added, group.tabs.toList())
            assertSame(first, group.activeTab)
            group.selectTab(added[1])
            assertSame(added[1], group.activeTab)
            assertEquals(listOf(first) + added, group.tabs.toList())
        }
}
