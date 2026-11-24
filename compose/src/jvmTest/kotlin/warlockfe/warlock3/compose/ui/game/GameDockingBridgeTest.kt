package warlockfe.warlock3.compose.ui.game

import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.runComposeUiTest
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.WindowState
import androidx.room3.Room
import com.seanproctor.docking.desktop.FloatingDockWindows
import com.seanproctor.docking.model.DockLayout
import com.seanproctor.docking.model.DockNode
import com.seanproctor.docking.model.DockRegion
import com.seanproctor.docking.model.DockWindow
import com.seanproctor.docking.model.DockableId
import com.seanproctor.docking.model.NodeId
import com.seanproctor.docking.model.WindowBounds
import com.seanproctor.docking.model.WindowId
import com.seanproctor.docking.model.WindowKind
import com.seanproctor.docking.persistence.DockingPersistence
import com.seanproctor.docking.persistence.restoreLayout
import com.seanproctor.docking.state.DockState
import com.seanproctor.docking.state.DockTarget
import com.seanproctor.docking.ui.platformDockCapabilities
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import kotlinx.io.files.Path
import kotlinx.io.files.SystemFileSystem
import warlockfe.warlock3.compose.AppContainer
import warlockfe.warlock3.compose.crash.CrashReporter
import warlockfe.warlock3.compose.crash.CrashReporting
import warlockfe.warlock3.compose.desktop.ui.game.DetachedWindowsForTab
import warlockfe.warlock3.compose.model.GameScreen
import warlockfe.warlock3.compose.model.GameState
import warlockfe.warlock3.compose.openPrefsDatabase
import warlockfe.warlock3.core.client.ClientEvent
import warlockfe.warlock3.core.client.WarlockClient
import warlockfe.warlock3.core.prefs.PrefsDatabase
import warlockfe.warlock3.core.util.SoundPlayer
import warlockfe.warlock3.core.util.WarlockDirs
import warlockfe.warlock3.core.window.WindowInfo
import warlockfe.warlock3.core.window.WindowLocation
import warlockfe.warlock3.core.window.WindowType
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
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.hours

/**
 * The docking bridge runs on the connection's own scope so a tab switch must not disturb it: the
 * arrangement survives its UI leaving composition, and the debounced save still reaches storage.
 * Driven through [rememberGameDockState] and a real [GameViewModel] rather than a hand-built
 * [GameDockSession], so a bridge that cancelled its job on unmount would fail here.
 */
@OptIn(ExperimentalTestApi::class)
class GameDockingBridgeTest {
    /**
     * The desktop UI thread, where the view model's main-dispatcher work runs. [hold] keeps
     * dispatches back, so a test can say exactly how far that work has got when a later step runs.
     */
    private class Edt : CoroutineDispatcher() {
        private val lock = Any()
        private var held = false
        private val deferred = ArrayDeque<Runnable>()

        /** Stop delivering dispatches until [release]: they queue in order instead. */
        fun hold() {
            synchronized(lock) { held = true }
        }

        fun release() {
            val queued =
                synchronized(lock) {
                    held = false
                    deferred.toList().also { deferred.clear() }
                }
            queued.forEach { EventQueue.invokeLater(it) }
        }

        override fun isDispatchNeeded(context: CoroutineContext): Boolean = synchronized(lock) { held } || !EventQueue.isDispatchThread()

        override fun dispatch(
            context: CoroutineContext,
            block: Runnable,
        ) {
            synchronized(lock) {
                if (held) {
                    deferred.add(block)
                    return
                }
            }
            EventQueue.invokeLater(block)
        }
    }

    private val edt = Edt()

    /** A connected client with a character and two windows, without opening a socket. */
    private class ScriptedClient(
        delegate: WarlockClient,
    ) : WarlockClient by delegate {
        override val eventFlow = MutableSharedFlow<ClientEvent>(extraBufferCapacity = 16)
        override val characterId = MutableStateFlow<String?>("char-1")
        override val windowInfo =
            MutableStateFlow(
                listOf(
                    info("main", WindowLocation.CENTER),
                    info("thoughts", WindowLocation.LEFT),
                ),
            )

        override suspend fun connect(key: String) = Unit
    }

    private fun anchorOf(
        layout: DockLayout,
        name: String,
    ) = currentAnchorOf(layout.mainWindow.root!!, name)

    @Test
    fun `a tab switch before the debounce keeps the moved pane and saves it`() =
        runComposeUiTest {
            Dispatchers.setMain(edt)
            val dir = Files.createTempDirectory("warlock-dock-bridge")
            val database =
                openPrefsDatabase(Path(dir.toString()), SystemFileSystem) { Room.databaseBuilder<PrefsDatabase>(name = it) }
            var container: AppContainer? = null
            var viewModel: GameViewModel? = null
            try {
                container = appContainer(database)
                val registry = container.windowRegistryFactory.create()
                val client = ScriptedClient(container.warlockClientFactory.createClient(registry, NetworkSocket(Dispatchers.Default)))
                val gameState = GameState()
                runBlocking { container.gameViewModelFactory.connect(client, "key", registry, gameState) }
                val gameModel = assertIs<GameScreen.ConnectedGameState>(gameState.screen).viewModel
                viewModel = gameModel
                gameModel.openWindow("thoughts")

                val shown = mutableStateOf(true)
                var dock: DockState? = null
                setContent {
                    if (shown.value) {
                        val state =
                            rememberGameDockState(
                                viewModel = gameModel,
                                trailingActions = { _, _ -> },
                                windowContent = { },
                            )
                        SideEffect { dock = state }
                    }
                }
                waitForIdle()
                waitUntil(timeoutMillis = 5_000) { dock?.isOpen(DockableId("thoughts")) == true }
                val initial = assertNotNull(dock)
                val thoughts = DockableId("thoughts")
                assertEquals(WindowLocation.LEFT.anchor, currentAnchorOf(initial.layout.mainWindow.root!!, "thoughts"))

                // Move the pane through the same dock API the user's drag goes through...
                runOnIdle { initial.dock(thoughts, DockTarget.Root(), DockRegion.East) }
                // ...then leave the tab before the one-second save debounce expires.
                shown.value = false
                waitForIdle()

                var saved: String? = null
                waitUntil(timeoutMillis = 5_000) {
                    saved = runBlocking { container.characterSettingsRepository.get("char-1", DOCK_LAYOUT_KEY) }
                    saved != null
                }
                val restored = DockState(initialLayout = gameDockLayout())
                restored.restoreLayout(
                    DockingPersistence.decode(assertNotNull(saved)),
                    mergeFloatingWindows = !platformDockCapabilities.floatingWindows,
                )
                assertEquals(WindowLocation.RIGHT.anchor, anchorOf(restored.layout, "thoughts"))

                // Coming back shows the same live arrangement, not a layout reset to the defaults.
                shown.value = true
                waitForIdle()
                val returned = assertNotNull(dock)
                assertSame(initial, returned)
                assertEquals(WindowLocation.RIGHT.anchor, currentAnchorOf(returned.layout.mainWindow.root!!, "thoughts"))
            } finally {
                // The game's collectors and the container's selector must stop before the database closes.
                viewModel?.let { runBlocking { it.close() } }
                container?.let { runBlocking { it.close() } }
                database.close()
                dir.toFile().deleteRecursively()
            }
        }

    /**
     * A close is what stops the connection's save collection, so the close itself must write the
     * live arrangement: the move may still be waiting for the bridge's observer when the tab goes,
     * and the long debounce below means nothing else can write it.
     */
    @Test
    fun `closing an inactive tab before the debounce stores the pane it moved`() =
        runComposeUiTest {
            Dispatchers.setMain(edt)
            val dir = Files.createTempDirectory("warlock-dock-close")
            val database =
                openPrefsDatabase(Path(dir.toString()), SystemFileSystem) { Room.databaseBuilder<PrefsDatabase>(name = it) }
            var container: AppContainer? = null
            var model: GameViewModel? = null
            try {
                container = appContainer(database)
                val registry = container.windowRegistryFactory.create()
                val client = ScriptedClient(container.warlockClientFactory.createClient(registry, NetworkSocket(Dispatchers.Default)))
                val gameState = GameState()
                runBlocking { container.gameViewModelFactory.connect(client, "key", registry, gameState) }
                val gameModel = assertIs<GameScreen.ConnectedGameState>(gameState.screen).viewModel
                model = gameModel
                gameModel.dockSession.saveDebounce = 1.hours
                gameModel.openWindow("thoughts")

                val shown = mutableStateOf(true)
                var dock: DockState? = null
                var leftComposition = false
                setContent {
                    if (shown.value) {
                        DisposableEffect(Unit) { onDispose { leftComposition = true } }
                        val state = rememberGameDockState(gameModel, trailingActions = { _, _ -> }, windowContent = { })
                        SideEffect { dock = state }
                    }
                }
                waitForIdle()
                waitUntil(timeoutMillis = 5_000) { dock?.isOpen(DockableId("thoughts")) == true }
                val initial = assertNotNull(dock)

                // Hold the connection's main-dispatcher work first, so the bridge's observer - the
                // only thing that records a move for the debounced save - cannot run until the
                // close has flushed. Without the hold the observer would be free to record the move
                // while the tab unmounts, and a close that only wrote what was recorded would pass.
                edt.hold()
                runOnIdle { initial.dock(DockableId("thoughts"), DockTarget.Root(), DockRegion.East) }
                shown.value = false
                waitForIdle()
                assertTrue(leftComposition, "the tab must have left composition before the close")
                assertFalse(gameModel.dockSession.hasPendingSave, "the held observer must not have recorded the move")

                // The close reaches its flush with the observer still held, so it has to read the
                // live layout itself: nothing recorded the move for it.
                runBlocking { gameModel.close() }
                model = null
                assertFalse(gameModel.dockSession.hasPendingSave)

                val saved = runBlocking { container.characterSettingsRepository.get("char-1", DOCK_LAYOUT_KEY) }
                val restored = DockState(initialLayout = gameDockLayout())
                restored.restoreLayout(
                    DockingPersistence.decode(assertNotNull(saved, "the move must survive the close")),
                    mergeFloatingWindows = !platformDockCapabilities.floatingWindows,
                )
                assertEquals(WindowLocation.RIGHT.anchor, anchorOf(restored.layout, "thoughts"))
            } finally {
                // A failure before the close under test must not leave its collectors, client, or
                // window registry running against the database this tears down.
                model?.let { runBlocking { it.close() } }
                edt.release()
                container?.let { runBlocking { it.close() } }
                database.close()
                dir.toFile().deleteRecursively()
            }
        }

    /**
     * File -> Disconnect closes the connection and leaves the tab open with its dock. That first
     * close is a final write for the arrangement as it stood, and the user can still rearrange the
     * disconnected tab before closing it. The tab close is a second close of the same view model,
     * and must write the arrangement it finds then rather than treat the first close as the end.
     */
    @Test
    fun `a tab closed after a disconnect stores the pane it moved while disconnected`() =
        runComposeUiTest {
            Dispatchers.setMain(edt)
            val dir = Files.createTempDirectory("warlock-dock-disconnect")
            val database =
                openPrefsDatabase(Path(dir.toString()), SystemFileSystem) { Room.databaseBuilder<PrefsDatabase>(name = it) }
            var container: AppContainer? = null
            var model: GameViewModel? = null
            try {
                container = appContainer(database)
                val registry = container.windowRegistryFactory.create()
                val client = ScriptedClient(container.warlockClientFactory.createClient(registry, NetworkSocket(Dispatchers.Default)))
                val gameState = GameState()
                runBlocking { container.gameViewModelFactory.connect(client, "key", registry, gameState) }
                val gameModel = assertIs<GameScreen.ConnectedGameState>(gameState.screen).viewModel
                model = gameModel
                gameModel.dockSession.saveDebounce = 1.hours
                gameModel.openWindow("thoughts")

                var dock: DockState? = null
                setContent {
                    val state = rememberGameDockState(gameModel, trailingActions = { _, _ -> }, windowContent = { })
                    SideEffect { dock = state }
                }
                waitForIdle()
                waitUntil(timeoutMillis = 5_000) { dock?.isOpen(DockableId("thoughts")) == true }
                val initial = assertNotNull(dock)
                assertEquals(WindowLocation.LEFT.anchor, currentAnchorOf(initial.layout.mainWindow.root!!, "thoughts"))

                // Read where the stored arrangement puts the window, without consuming the write.
                fun savedAnchor() =
                    anchorOf(
                        DockState(initialLayout = gameDockLayout())
                            .apply {
                                restoreLayout(
                                    DockingPersistence.decode(
                                        assertNotNull(
                                            runBlocking { container.characterSettingsRepository.get("char-1", DOCK_LAYOUT_KEY) },
                                        ),
                                    ),
                                    mergeFloatingWindows = !platformDockCapabilities.floatingWindows,
                                )
                            }.layout,
                        "thoughts",
                    )

                // Disconnect: the connection is closed but the tab and its dock stay up.
                runBlocking { gameModel.close() }
                assertEquals(WindowLocation.LEFT.anchor, savedAnchor())

                // Rearrange the disconnected tab, then close it: this second close must save it.
                runOnIdle { initial.dock(DockableId("thoughts"), DockTarget.Root(), DockRegion.East) }
                runBlocking { gameModel.close() }
                model = null

                assertEquals(WindowLocation.RIGHT.anchor, savedAnchor(), "the post-disconnect move must survive the tab close")
            } finally {
                model?.let { runBlocking { it.close() } }
                container?.let { runBlocking { it.close() } }
                database.close()
                dir.toFile().deleteRecursively()
            }
        }

    // Both dock sessions number their first floating window `float-1`; the tab must scope it.
    @Test
    fun `switching tabs with the same floating window id keeps their geometry apart`() =
        runComposeUiTest {
            Dispatchers.setMain(edt)
            val first = GameState()
            val second = GameState()
            val firstState = dockStateWithFloating(WindowBounds(20f, 30f, 320f, 240f))
            val secondState = dockStateWithFloating(WindowBounds(60f, 70f, 480f, 360f))
            assertEquals(
                firstState.layout.floatingWindows
                    .single()
                    .id,
                secondState.layout.floatingWindows
                    .single()
                    .id,
            )
            val active = mutableStateOf(first)
            val states = mapOf(first to firstState, second to secondState)
            val windows = mutableMapOf<GameState, WindowState>()
            setContent {
                DetachedWindowsForTab(active.value, null) {
                    FloatingDockWindows(states.getValue(active.value)) { model ->
                        windows[active.value] = model.state
                    }
                }
            }
            waitForIdle()
            val firstWindow = assertNotNull(windows[first])
            assertEquals(320.dp, firstWindow.size.width)
            active.value = second
            waitForIdle()
            val secondWindow = assertNotNull(windows[second])
            assertNotSame(firstWindow, secondWindow)
            assertEquals(480.dp, secondWindow.size.width)
        }

    @AfterTest
    fun tearDown() = Dispatchers.resetMain()

    private fun dockStateWithFloating(bounds: WindowBounds): DockState {
        val leaf = DockNode.Leaf(NodeId("node-1"), DockableId("thoughts"))
        return DockState(
            DockLayout(
                listOf(
                    DockWindow(WindowId("main"), WindowKind.Main, leaf),
                    DockWindow(WindowId("float-1"), WindowKind.Floating, leaf, bounds = bounds),
                ),
            ),
        )
    }

    private fun appContainer(db: PrefsDatabase): AppContainer {
        val tmp = System.getProperty("java.io.tmpdir")
        return AppContainer(
            db,
            WarlockDirs(tmp, tmp, tmp, tmp),
            SystemFileSystem,
            object : SoundPlayer {
                override suspend fun playSound(filename: String): String? = null
            },
            { throw UnsupportedOperationException() },
            CrashReporting(tmp, tmp, SystemFileSystem, NoopReporter, Dispatchers.Unconfined),
            Dispatchers.Default,
        )
    }

    private object NoopReporter : CrashReporter {
        override fun start(onReport: (eventId: String, json: String) -> Unit) = Unit

        override fun stop() = Unit
    }

    private companion object {
        fun info(
            name: String,
            location: WindowLocation,
        ) = WindowInfo(
            name = name,
            title = name,
            subtitle = null,
            windowType = WindowType.STREAM,
            showTimestamps = false,
            backgroundImage = null,
            location = location,
        )
    }
}
