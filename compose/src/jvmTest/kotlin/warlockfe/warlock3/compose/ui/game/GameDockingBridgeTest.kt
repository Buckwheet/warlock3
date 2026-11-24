package warlockfe.warlock3.compose.ui.game

import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.runComposeUiTest
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.WindowState
import androidx.lifecycle.viewModelScope
import androidx.room3.Room
import com.seanproctor.docking.desktop.FloatingDockWindows
import com.seanproctor.docking.model.AnchorId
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
import com.seanproctor.docking.persistence.captureLayout
import com.seanproctor.docking.persistence.restoreLayout
import com.seanproctor.docking.state.DockState
import com.seanproctor.docking.state.DockTarget
import com.seanproctor.docking.ui.platformDockCapabilities
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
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
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.milliseconds

/**
 * The docking bridge runs on the dock's own scope so a tab switch must not disturb it, and neither
 * must a Disconnect: the arrangement survives its UI leaving composition, and the debounced save
 * still reaches storage. Driven through [rememberGameDockState] and a real [GameViewModel] rather
 * than a hand-built [GameDockSession], so a bridge that cancelled its job on unmount fails here.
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
        character: String? = "char-1",
        windows: List<WindowInfo> =
            listOf(
                info("main", WindowLocation.CENTER),
                info("thoughts", WindowLocation.LEFT),
            ),
    ) : WarlockClient by delegate {
        override val eventFlow = MutableSharedFlow<ClientEvent>(extraBufferCapacity = 16)
        override val characterId = MutableStateFlow<String?>(character)
        override val windowInfo = MutableStateFlow(windows)

        override suspend fun connect(key: String) = Unit
    }

    private fun anchorOf(
        layout: DockLayout,
        name: String,
    ) = currentAnchorOf(layout.mainWindow.root!!, name)

    /** Where the stored arrangement puts [name], read without consuming the write. */
    private suspend fun savedAnchor(
        container: AppContainer?,
        name: String,
    ): AnchorId? {
        val saved = assertNotNull(container).characterSettingsRepository.get("char-1", DOCK_LAYOUT_KEY)
        val state = DockState(initialLayout = gameDockLayout())
        state.restoreLayout(
            DockingPersistence.decode(assertNotNull(saved, "the close must have stored an arrangement")),
            mergeFloatingWindows = !platformDockCapabilities.floatingWindows,
        )
        return anchorOf(state.layout, name)
    }

    /** The stored arrangement, read without consuming the write. */
    private suspend fun savedLayout(container: AppContainer?): String? =
        container?.characterSettingsRepository?.get("char-1", DOCK_LAYOUT_KEY)

    /** A stored arrangement that puts thoughts on the right, unlike the default on the left. */
    private fun seededLayout(): String {
        val state = DockState(initialLayout = gameDockLayout())
        state.dock(DockableId("thoughts"), DockTarget.Root(), DockRegion.East)
        return DockingPersistence.encode(state.captureLayout())
    }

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
                        val state = rememberGameDockState(gameModel, trailingActions = { _, _ -> }, windowContent = { })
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
     * A close is what stops the connection's save collection, so it must write the live arrangement:
     * the move may still be waiting for the observer, and the long debounce means nothing else can.
     * Here the dock restore is still pending and its UI work is held too, so neither the restore nor
     * any observer has seen the move by the time the close runs.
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
                // No character yet: the dock's restore stays pending, so only the fallback layout
                // runs. It uses the default spot, which the move below changes.
                val client =
                    ScriptedClient(
                        container.warlockClientFactory.createClient(registry, NetworkSocket(Dispatchers.Default)),
                        character = null,
                    )
                val gameState = GameState()
                runBlocking { container.gameViewModelFactory.connect(client, "key", registry, gameState) }
                val gameModel = assertIs<GameScreen.ConnectedGameState>(gameState.screen).viewModel
                model = gameModel
                gameModel.dockSession.saveDebounce = 1.hours
                gameModel.dockSession.characterWait = 100.milliseconds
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
                assertFalse(gameModel.dockSession.restoreFinished.isCompleted, "the restore must still be pending")

                // Hold the connection's main-dispatcher work first, so no observer can record the
                // move before the close flushes. Without the hold a close that only wrote what was
                // recorded would pass.
                edt.hold()
                runOnIdle { initial.dock(DockableId("thoughts"), DockTarget.Root(), DockRegion.East) }
                shown.value = false
                waitForIdle()
                assertTrue(leftComposition, "the tab must have left composition before the close")
                assertFalse(gameModel.dockSession.hasPendingSave, "nothing may have recorded the move")

                // The close reaches its flush with the restore and the observer still held, so it
                // has to compare the live layout itself. It then waits for the dock's own scope to
                // stop, and that scope is dispatched on the held UI thread - so the test releases it
                // once the write has landed rather than before the close starts.
                client.characterId.value = "char-1"
                val closing = CompletableDeferred<Unit>()
                CoroutineScope(Dispatchers.Default).launch {
                    gameModel.close()
                    closing.complete(Unit)
                }
                waitUntil(timeoutMillis = 5_000) {
                    runBlocking { assertNotNull(container).characterSettingsRepository.get("char-1", DOCK_LAYOUT_KEY) } != null
                }
                assertFalse(gameModel.dockSession.hasPendingSave)
                edt.release()
                runBlocking { withTimeout(5_000) { closing.await() } }
                model = null

                val saved = runBlocking { container.characterSettingsRepository.get("char-1", DOCK_LAYOUT_KEY) }
                val restored = DockState(initialLayout = gameDockLayout())
                restored.restoreLayout(
                    DockingPersistence.decode(assertNotNull(saved, "the move must survive the close")),
                    mergeFloatingWindows = !platformDockCapabilities.floatingWindows,
                )
                assertEquals(WindowLocation.RIGHT.anchor, anchorOf(restored.layout, "thoughts"))
            } finally {
                // A failure before the close under test must not leave its collectors running here.
                // Release first: the close now waits for the dock's own (UI-dispatched) scope.
                edt.release()
                model?.let { runBlocking { it.close() } }
                container?.let { runBlocking { it.close() } }
                database.close()
                dir.toFile().deleteRecursively()
            }
        }

    /**
     * File -> Disconnect leaves the tab open with its dock, and the user can still rearrange it before
     * closing the tab. Here it lands while the dock restore still waits for the character's saved
     * windows: the tab's close is a second close that must write what the user rearranged there.
     */
    @Test
    fun `a tab closed after a disconnect during the dock restore stores the pane it moved`() =
        runComposeUiTest {
            Dispatchers.setMain(edt)
            val dir = Files.createTempDirectory("warlock-dock-restore")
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
                gameModel.dockSession.characterWait = 100.milliseconds
                gameModel.openWindow("thoughts")

                // Hold the connection's work, so the Disconnect lands before the dock restore runs.
                edt.hold()
                var dock: DockState? = null
                setContent {
                    val state = rememberGameDockState(gameModel, trailingActions = { _, _ -> }, windowContent = { })
                    SideEffect { dock = state }
                }
                waitForIdle()
                runBlocking { withTimeout(5_000) { gameModel.close(keepDockSession = true) } }
                assertFalse(gameModel.dockSession.restoreStarted, "the disconnect must land before the restore runs")
                edt.release()

                // The fallback arrangement the disconnected tab lays out once the restore gives up.
                waitUntil(timeoutMillis = 5_000) { dock?.isOpen(DockableId("thoughts")) == true }
                runOnIdle { assertNotNull(dock).dock(DockableId("thoughts"), DockTarget.Root(), DockRegion.East) }
                waitUntil(timeoutMillis = 5_000) { gameModel.dockSession.hasPendingSave }
                runBlocking { gameModel.close() }
                model = null

                assertEquals(WindowLocation.RIGHT.anchor, savedAnchor(assertNotNull(container), "thoughts"))
            } finally {
                // Release first: the close below waits for the dock's own (UI-dispatched) scope.
                edt.release()
                model?.let { runBlocking { it.close() } }
                container?.let { runBlocking { it.close() } }
                database.close()
                dir.toFile().deleteRecursively()
            }
        }

    /**
     * A close while the dock restore is still pending must leave the character's saved arrangement
     * alone. The live dock is still the defaults at that point, so writing it - which a Disconnect
     * followed by a tab close used to do - would erase what the restore has not read yet. The
     * restore is held through both closes: it never gets the chance to apply the saved arrangement,
     * so the only safe outcome is that the seed is still there afterwards.
     */
    @Test
    fun `closing during the dock restore preserves the character's saved arrangement`() =
        runComposeUiTest {
            Dispatchers.setMain(edt)
            val dir = Files.createTempDirectory("warlock-dock-preserve")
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
                gameModel.openWindow("thoughts")

                // The arrangement the pending restore would put back: thoughts on the right.
                val seeded = seededLayout()
                runBlocking { container.characterSettingsRepository.save("char-1", DOCK_LAYOUT_KEY, seeded) }
                gameModel.dockSession.characterWait = 100.milliseconds

                // Hold the dock's own dispatcher, so the restore never gets past its first dispatch.
                edt.hold()
                setContent {
                    rememberGameDockState(gameModel, trailingActions = { _, _ -> }, windowContent = { })
                }
                waitForIdle()
                assertFalse(gameModel.dockSession.restoreFinished.isCompleted, "the restore must still be pending")

                // File -> Disconnect leaves the tab up with its untouched default dock. That first
                // close must not write those defaults over the arrangement still waiting to load.
                runBlocking { withTimeout(5_000) { gameModel.close(keepDockSession = true) } }
                assertEquals(
                    seeded,
                    runBlocking { container.characterSettingsRepository.get("char-1", DOCK_LAYOUT_KEY) },
                    "a disconnect during the pending restore must not write the default dock",
                )

                // Close the tab while the restore is still held, so it cannot have applied the saved
                // arrangement. The close cancels and joins the dock's scope, which needs the held
                // dispatcher to finish, so release it once the flush has decided not to write.
                val closing = CompletableDeferred<Unit>()
                CoroutineScope(Dispatchers.Default).launch {
                    gameModel.close()
                    closing.complete(Unit)
                }
                waitUntil(timeoutMillis = 5_000) {
                    gameModel.dockSession.scope.coroutineContext[Job]
                        ?.isCancelled == true
                }
                edt.release()
                runBlocking { withTimeout(5_000) { closing.await() } }
                model = null

                assertEquals(
                    seeded,
                    runBlocking { container.characterSettingsRepository.get("char-1", DOCK_LAYOUT_KEY) },
                    "closing the tab during the pending restore must leave the saved arrangement intact",
                )
            } finally {
                edt.release()
                model?.let { runBlocking { it.close() } }
                container?.let { runBlocking { it.close() } }
                database.close()
                dir.toFile().deleteRecursively()
            }
        }

    /**
     * The platform places a fallback-opened detached window itself. That bounds update alone must not
     * read as an edit, or a close during the pending restore would write the fallback arrangement over
     * the character's saved one.
     */
    @Test
    fun `a detached pane the platform places during the pending restore leaves the saved layout alone`() =
        runComposeUiTest {
            Dispatchers.setMain(edt)
            val dir = Files.createTempDirectory("warlock-dock-auto-detach")
            val database = openPrefsDatabase(Path(dir.toString()), SystemFileSystem) { Room.databaseBuilder<PrefsDatabase>(name = it) }
            var container: AppContainer? = null
            var model: GameViewModel? = null
            try {
                container = appContainer(database)
                val registry = container.windowRegistryFactory.create()
                // No character: the restore waits forever, so only the fallback layout runs.
                val client =
                    ScriptedClient(
                        container.warlockClientFactory.createClient(registry, NetworkSocket(Dispatchers.Default)),
                        character = null,
                        windows = listOf(info("main", WindowLocation.CENTER), info("thoughts", WindowLocation.DETACHED)),
                    )
                val gameState = GameState()
                runBlocking { container.gameViewModelFactory.connect(client, "key", registry, gameState) }
                val gameModel = assertIs<GameScreen.ConnectedGameState>(gameState.screen).viewModel
                model = gameModel
                val seeded = seededLayout()
                runBlocking { container.characterSettingsRepository.save("char-1", DOCK_LAYOUT_KEY, seeded) }
                gameModel.dockSession.characterWait = 100.milliseconds
                gameModel.openWindow("thoughts")

                var dock: DockState? = null
                setContent {
                    val state = rememberGameDockState(gameModel, trailingActions = { _, _ -> }, windowContent = { })
                    SideEffect { dock = state }
                }
                waitForIdle()
                waitUntil(timeoutMillis = 5_000) { dock?.layout?.floatingWindows?.isNotEmpty() == true }
                assertFalse(gameModel.dockSession.restoreFinished.isCompleted, "the restore must still be pending")

                // The platform places the detached window; no user input is involved.
                val floating = assertNotNull(dock).layout.floatingWindows.single()
                runOnIdle { assertNotNull(dock).setWindowBounds(floating.id, WindowBounds(40f, 50f, 520f, 400f)) }
                waitForIdle()

                // Freeze the dock so the restore stays pending, and give the writer its character.
                edt.hold()
                client.characterId.value = "char-1"
                runBlocking { withTimeout(5_000) { gameModel.close(keepDockSession = true) } }
                assertEquals(seeded, runBlocking { savedLayout(container) }, "the placement must not write the fallback dock")
                edt.release()
                runBlocking { withTimeout(5_000) { gameModel.close() } }
                model = null
                assertEquals(seeded, runBlocking { savedLayout(container) }, "the close must leave the saved arrangement intact")
            } finally {
                edt.release()
                model?.let { runBlocking { it.close() } }
                container?.let { runBlocking { it.close() } }
                database.close()
                dir.toFile().deleteRecursively()
            }
        }

    /**
     * A reconcile that opens another window must not absorb an earlier user move into its programmatic
     * baseline. The restore is still pending on close, so only the separate edit latch saves the move.
     */
    @Test
    fun `a move before a reconcile during the pending restore is saved when the tab closes`() =
        runComposeUiTest {
            Dispatchers.setMain(edt)
            val dir = Files.createTempDirectory("warlock-dock-move-reconcile")
            val database = openPrefsDatabase(Path(dir.toString()), SystemFileSystem) { Room.databaseBuilder<PrefsDatabase>(name = it) }
            var container: AppContainer? = null
            var model: GameViewModel? = null
            try {
                container = appContainer(database)
                val registry = container.windowRegistryFactory.create()
                // No character: the restore stays pending while the fallback lays the windows out.
                val client =
                    ScriptedClient(
                        container.warlockClientFactory.createClient(registry, NetworkSocket(Dispatchers.Default)),
                        character = null,
                        windows =
                            listOf(
                                info("main", WindowLocation.CENTER),
                                info("thoughts", WindowLocation.LEFT),
                                info("room", WindowLocation.RIGHT),
                            ),
                    )
                val gameState = GameState()
                runBlocking { container.gameViewModelFactory.connect(client, "key", registry, gameState) }
                val gameModel = assertIs<GameScreen.ConnectedGameState>(gameState.screen).viewModel
                model = gameModel
                // The saved arrangement differs from both the default and the move below, so only a
                // close that wrote the user's move can produce the expected anchor.
                runBlocking { container.characterSettingsRepository.save("char-1", DOCK_LAYOUT_KEY, seededLayout()) }
                gameModel.dockSession.characterWait = 100.milliseconds
                gameModel.openWindow("thoughts")

                var dock: DockState? = null
                setContent {
                    val state = rememberGameDockState(gameModel, trailingActions = { _, _ -> }, windowContent = { })
                    SideEffect { dock = state }
                }
                waitForIdle()
                waitUntil(timeoutMillis = 5_000) { dock?.isOpen(DockableId("thoughts")) == true }
                assertFalse(gameModel.dockSession.restoreFinished.isCompleted, "the restore must still be pending")

                // A real user move, while the restore is pending...
                runOnIdle {
                    assertNotNull(dock).dock(DockableId("thoughts"), DockTarget.Root(), DockRegion.North)
                }
                // ...then a reconcile that opens another window; it must not fold the move in.
                gameModel.openWindow("room")
                waitUntil(timeoutMillis = 5_000) { dock?.isOpen(DockableId("room")) == true }

                // Freeze the dock so the restore stays pending; only the close's decision can save.
                edt.hold()
                client.characterId.value = "char-1"
                runBlocking { withTimeout(5_000) { gameModel.close(keepDockSession = true) } }
                val moved = savedAnchor(assertNotNull(container), "thoughts")
                assertEquals(WindowLocation.CENTER.anchor, moved, "the move must survive the close")
                edt.release()
                runBlocking { withTimeout(5_000) { gameModel.close() } }
                model = null
            } finally {
                edt.release()
                model?.let { runBlocking { it.close() } }
                container?.let { runBlocking { it.close() } }
                database.close()
                dir.toFile().deleteRecursively()
            }
        }

    /**
     * A Disconnect writes the arrangement as it stands, and the dock stays editable afterwards. A
     * move made there must still reach storage from the tab's close - not be skipped as a duplicate
     * of the write the disconnect already made.
     */
    @Test
    fun `a tab closed after a disconnect stores a pane moved while disconnected`() =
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
                waitUntil(timeoutMillis = 5_000) {
                    gameModel.dockSession.restoreFinished.isCompleted && dock?.isOpen(DockableId("thoughts")) == true
                }
                val initial = assertNotNull(dock)
                assertEquals(WindowLocation.LEFT.anchor, currentAnchorOf(initial.layout.mainWindow.root!!, "thoughts"))

                // Disconnect: the first close writes the arrangement as it stands.
                runBlocking { gameModel.close(keepDockSession = true) }
                assertEquals(
                    WindowLocation.LEFT.anchor,
                    savedAnchor(assertNotNull(container), "thoughts"),
                    "the disconnect must have written the arrangement",
                )

                // Rearrange the kept-alive dock; the debounce is held, so only the final close can
                // save the move.
                runOnIdle { assertNotNull(dock).dock(DockableId("thoughts"), DockTarget.Root(), DockRegion.East) }
                runBlocking { gameModel.close() }
                model = null

                assertEquals(
                    WindowLocation.RIGHT.anchor,
                    savedAnchor(assertNotNull(container), "thoughts"),
                    "the post-disconnect move must survive the tab close",
                )
            } finally {
                model?.let { runBlocking { it.close() } }
                container?.let { runBlocking { it.close() } }
                database.close()
                dir.toFile().deleteRecursively()
            }
        }

    /**
     * A reconnect replaces this model, and the dock's observer and saves live on a scope of their
     * own. Nothing would stop them when viewModelScope is cancelled, so reconnect must cancel and
     * wait for that scope before it retires the model - and the tab tracks that retirement, because
     * the factory's connect count has already dropped the replaced model by then.
     */
    @Test
    fun `reconnect awaits the replaced model's dock job and the tab's retirement`() =
        runComposeUiTest {
            Dispatchers.setMain(edt)
            val dir = Files.createTempDirectory("warlock-dock-reconnect")
            val database =
                openPrefsDatabase(Path(dir.toString()), SystemFileSystem) { Room.databaseBuilder<PrefsDatabase>(name = it) }
            var container: AppContainer? = null
            var model: GameViewModel? = null
            // A job on the dock's scope and one on the model's own. The dock's finally holds the
            // join open, so the model's cannot finish unless reconnect skipped the wait.
            val dockStopping = CompletableDeferred<Unit>()
            val letDockFinish = CompletableDeferred<Unit>()
            val modelStopped = CompletableDeferred<Unit>()
            try {
                container = appContainer(database)
                val registry = container.windowRegistryFactory.create()
                val client = ScriptedClient(container.warlockClientFactory.createClient(registry, NetworkSocket(Dispatchers.Default)))
                val gameState = GameState()
                // A real reconnect: the action dials again and publishes its replacement on the tab.
                lateinit var reconnect: suspend () -> Unit
                reconnect = {
                    val nextRegistry = assertNotNull(container).windowRegistryFactory.create()
                    container.gameViewModelFactory.connect(
                        ScriptedClient(container.warlockClientFactory.createClient(nextRegistry, NetworkSocket(Dispatchers.Default))),
                        "key",
                        nextRegistry,
                        gameState,
                        reconnect = reconnect,
                    )
                }
                runBlocking { container.gameViewModelFactory.connect(client, "key", registry, gameState, reconnect = reconnect) }
                val gameModel = assertIs<GameScreen.ConnectedGameState>(gameState.screen).viewModel
                model = gameModel

                setContent {
                    rememberGameDockState(gameModel, trailingActions = { _, _ -> }, windowContent = { })
                }
                waitForIdle()
                waitUntil(timeoutMillis = 5_000) { gameModel.dockSession.restoreFinished.isCompleted }

                gameModel.dockSession.scope.launch {
                    try {
                        awaitCancellation()
                    } finally {
                        withContext(NonCancellable) {
                            dockStopping.complete(Unit)
                            letDockFinish.await()
                        }
                    }
                }
                gameModel.viewModelScope.launch {
                    try {
                        awaitCancellation()
                    } finally {
                        withContext(NonCancellable) { modelStopped.complete(Unit) }
                    }
                }

                gameModel.reconnect()
                waitUntil(timeoutMillis = 5_000) { dockStopping.isCompleted }
                val replacement = assertIs<GameScreen.ConnectedGameState>(gameState.screen).viewModel
                assertNotSame(gameModel, replacement)
                model = replacement
                assertFalse(modelStopped.isCompleted, "reconnect must wait for the dock job, not just cancel it")
                // The retirement must outlive the factory's connect count: it stays open until the
                // old dock's own finalizer has run.
                assertNull(withTimeoutOrNull(300) { gameState.awaitRetirements() })

                letDockFinish.complete(Unit)
                runBlocking { withTimeout(5_000) { modelStopped.await() } }
                runBlocking { withTimeout(5_000) { gameState.awaitRetirements() } }
            } finally {
                // Let the dock job's finally out even when an assertion above failed, so the close
                // below can still join it.
                letDockFinish.complete(Unit)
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
