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
import androidx.room3.useWriterConnection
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
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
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
import kotlin.time.Duration.Companion.seconds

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
        private val delegate: WarlockClient,
        character: String? = "char-1",
        windows: List<WindowInfo> = announcedWindows,
    ) : WarlockClient by delegate {
        override val eventFlow = MutableSharedFlow<ClientEvent>(extraBufferCapacity = 16)
        override val characterId = MutableStateFlow<String?>(character)
        override val windowInfo = MutableStateFlow(windows)

        var closed = false
            private set

        override suspend fun connect(key: String) = Unit

        override fun close() {
            closed = true
            delegate.close()
        }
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

    /** The same, with a second pane so a tab can move one and close the other. */
    private fun seededLayoutWithLogons(): String {
        val state = DockState(initialLayout = gameDockLayout())
        state.dock(DockableId("thoughts"), DockTarget.Root(), DockRegion.East)
        state.dock(DockableId("logons"), DockTarget.Root(), DockRegion.West)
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

                shown.value = true
                waitForIdle()
                val returned = assertNotNull(dock)
                assertSame(initial, returned)
                assertEquals(WindowLocation.RIGHT.anchor, currentAnchorOf(returned.layout.mainWindow.root!!, "thoughts"))
            } finally {
                viewModel?.let { runBlocking { it.close() } }
                closeContainer(container)
                database.close()
                dir.toFile().deleteRecursively()
            }
        }

    /**
     * A close stops the save collection, so it must write the live arrangement: the move may still be
     * waiting for the observer, and the long debounce means nothing else can.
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
                // No character yet, so only the fallback layout runs, which the move below changes.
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
                // Let the open-set pass record its baseline before the move, or it would absorb it.
                waitUntil(timeoutMillis = 5_000) { !gameModel.dockSession.inProgrammaticLayout }

                // Hold the main dispatcher, so no observer records the move before the close flushes.
                edt.hold()
                runOnIdle { initial.dock(DockableId("thoughts"), DockTarget.Root(), DockRegion.East) }
                shown.value = false
                waitForIdle()
                assertTrue(leftComposition, "the tab must have left composition before the close")
                assertFalse(gameModel.dockSession.hasPendingSave, "nothing may have recorded the move")

                // With the restore and observer held, the close must compare the live layout itself.
                // It then waits for the UI-dispatched dock scope, so release it once the write lands.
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
                // Release first: every close waits for the dock's own (UI-dispatched) scope.
                edt.release()
                model?.let { runBlocking { it.close() } }
                closeContainer(container)
                database.close()
                dir.toFile().deleteRecursively()
            }
        }

    /** A close cancelled while its settings flush waits for the save lock must still stop the client,
     * the view-model scope and the dock. */
    @Test
    fun `a close cancelled while the dock flush waits still stops the client and the dock`() =
        runBlocking {
            Dispatchers.setMain(edt)
            val dir = Files.createTempDirectory("warlock-dock-close-flush")
            val database =
                openPrefsDatabase(Path(dir.toString()), SystemFileSystem) { Room.databaseBuilder<PrefsDatabase>(name = it) }
            var container: AppContainer? = null
            var model: GameViewModel? = null
            try {
                container = appContainer(database)
                val registry = container.windowRegistryFactory.create()
                val client = ScriptedClient(container.warlockClientFactory.createClient(registry, NetworkSocket(Dispatchers.Default)))
                val gameState = GameState()
                container.gameViewModelFactory.connect(client, "key", registry, gameState)
                val gameModel = assertIs<GameScreen.ConnectedGameState>(gameState.screen).viewModel
                model = gameModel
                // From the EDT, so its finalizer is installed before the close can cancel it.
                val dockStopped = CompletableDeferred<Unit>()
                EventQueue.invokeAndWait {
                    gameModel.launchInDockScope {
                        try {
                            awaitCancellation()
                        } finally {
                            withContext(NonCancellable) { dockStopped.complete(Unit) }
                        }
                    }
                }
                // Holding the lock, start the close undispatched so it is suspended there when cancelled.
                gameModel.dockSession.saveMutex.lock()
                val close = CoroutineScope(Dispatchers.Default).launch(start = CoroutineStart.UNDISPATCHED) { gameModel.close() }
                close.cancel()
                gameModel.dockSession.saveMutex.unlock()
                close.join()
                assertTrue(dockStopped.isCompleted, "the cancelled close must still stop the tab's dock")
                assertTrue(client.closed, "the cancelled close must still close the client")
                assertTrue(assertNotNull(gameModel.viewModelScope.coroutineContext[Job]).isCancelled)
                assertEquals(0, withTimeout(5_000) { gameState.awaitRetirements() })
            } finally {
                model?.let { runBlocking { runCatching { it.close() } } }
                closeContainer(container)
                database.close()
                dir.toFile().deleteRecursively()
            }
        }

    /**
     * A Disconnect leaves the tab and dock editable; a move made there, during the pending restore,
     * must still reach storage from the tab's close.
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
                closeContainer(container)
                database.close()
                dir.toFile().deleteRecursively()
            }
        }

    /**
     * A close during the pending restore must leave the saved arrangement alone: the live dock is
     * still the defaults, and writing it would erase what the restore has not read yet.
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

                val seeded = seededLayout()
                runBlocking { container.characterSettingsRepository.save("char-1", DOCK_LAYOUT_KEY, seeded) }
                gameModel.dockSession.characterWait = 100.milliseconds

                edt.hold()
                setContent {
                    rememberGameDockState(gameModel, trailingActions = { _, _ -> }, windowContent = { })
                }
                waitForIdle()
                assertFalse(gameModel.dockSession.restoreFinished.isCompleted, "the restore must still be pending")

                // A Disconnect must not write the default dock over the arrangement still loading.
                runBlocking { withTimeout(5_000) { gameModel.close(keepDockSession = true) } }
                assertEquals(
                    seeded,
                    runBlocking { container.characterSettingsRepository.get("char-1", DOCK_LAYOUT_KEY) },
                    "a disconnect during the pending restore must not write the default dock",
                )

                // Close the tab while the restore is still held; release its dispatcher once the
                // flush has decided not to write.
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
                closeContainer(container)
                database.close()
                dir.toFile().deleteRecursively()
            }
        }

    /**
     * The platform places a fallback-opened detached window. That bounds update alone must not read as
     * an edit, or a close during the pending restore would write the fallback arrangement over it.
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
                // The open-set pass records this window as platform-placed before the platform moves it.
                waitUntil(timeoutMillis = 5_000) { !gameModel.dockSession.inProgrammaticLayout }

                val floating = assertNotNull(dock).layout.floatingWindows.single()
                runOnIdle { assertNotNull(dock).setWindowBounds(floating.id, WindowBounds(40f, 50f, 520f, 400f)) }
                waitForIdle()

                edt.hold()
                client.characterId.value = "char-1"
                runBlocking { withTimeout(5_000) { gameModel.close(keepDockSession = true) } }
                assertEquals(seeded, runBlocking { savedLayout(container) }, "the placement must not write the fallback dock")

                // Close while held: the flush decides before the close cancels and joins the dock.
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
                assertEquals(seeded, runBlocking { savedLayout(container) }, "the close must leave the saved arrangement intact")
            } finally {
                edt.release()
                model?.let { runBlocking { it.close() } }
                closeContainer(container)
                database.close()
                dir.toFile().deleteRecursively()
            }
        }

    /**
     * A reconcile must not absorb an earlier user move into its baseline: with the restore pending,
     * only the separate edit latch saves the move.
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
                // Only a close that wrote the move can produce the expected anchor.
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
                // Let the open-set pass record its baseline before the move, or it would absorb it.
                waitUntil(timeoutMillis = 5_000) { !gameModel.dockSession.inProgrammaticLayout }

                // Move on the dock's own thread, serialized with any later pass.
                withContext(edt) {
                    assertNotNull(dock).dock(DockableId("thoughts"), DockTarget.Root(), DockRegion.North)
                }
                // ...then a reconcile that opens another window; it must not fold the move in.
                gameModel.openWindow("room")
                // Wait for that reconcile pass to finish recording its baseline, not merely to have
                // opened the window: a close in the gap could save the move on a layout difference.
                waitUntil(timeoutMillis = 5_000) {
                    dock?.isOpen(DockableId("room")) == true && !gameModel.dockSession.inProgrammaticLayout
                }
                waitUntil(timeoutMillis = 5_000) { gameModel.dockSession.hasUserEdit }

                // The close is the first operation that can save the move: flush, then join the held scope.
                edt.hold()
                client.characterId.value = "char-1"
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
                    WindowLocation.CENTER.anchor,
                    savedAnchor(assertNotNull(container), "thoughts"),
                    "the move must survive the close",
                )
            } finally {
                edt.release()
                model?.let { runBlocking { it.close() } }
                closeContainer(container)
                database.close()
                dir.toFile().deleteRecursively()
            }
        }

    /**
     * A move made after a Disconnect must still reach storage from the tab's close, not be skipped
     * as a duplicate of the write the disconnect already made.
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

                runBlocking { gameModel.close(keepDockSession = true) }
                assertEquals(
                    WindowLocation.LEFT.anchor,
                    savedAnchor(assertNotNull(container), "thoughts"),
                    "the disconnect must have written the arrangement",
                )

                // The debounce is held, so only the final close can save the move.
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
                closeContainer(container)
                database.close()
                dir.toFile().deleteRecursively()
            }
        }

    /**
     * A reconnect's dock scope outlives viewModelScope, so reconnect must cancel and wait for it
     * before retiring the model; the tab tracks that retirement for a close.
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
            // The dock's finally holds its join open, so the model's cannot finish unless waited for.
            val dockStopping = CompletableDeferred<Unit>()
            val letDockFinish = CompletableDeferred<Unit>()
            val modelStopped = CompletableDeferred<Unit>()
            try {
                container = appContainer(database)
                val registry = container.windowRegistryFactory.create()
                val client = ScriptedClient(container.warlockClientFactory.createClient(registry, NetworkSocket(Dispatchers.Default)))
                val gameState = GameState()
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
                // Retirement outlives the connect count: it stays open until the dock's finalizer runs.
                assertNull(withTimeoutOrNull(300) { gameState.awaitRetirements() })

                letDockFinish.complete(Unit)
                runBlocking { withTimeout(5_000) { modelStopped.await() } }
                runBlocking { withTimeout(5_000) { gameState.awaitRetirements() } }
            } finally {
                // Let the dock job's finally out even when an assertion failed, so close can join it.
                letDockFinish.complete(Unit)
                model?.let { runBlocking { it.close() } }
                closeContainer(container)
                database.close()
                dir.toFile().deleteRecursively()
            }
        }

    /**
     * A reconnect cancelled by its action after publishing never reaches the release in its own
     * block: the cancellation path must close the old client before the retirement a close waits on.
     */
    @Test
    fun `a reconnect cancelled after publishing releases the old client before it retires`() =
        runComposeUiTest {
            Dispatchers.setMain(edt)
            val dir = Files.createTempDirectory("warlock-dock-cancelled-reconnect")
            val database =
                openPrefsDatabase(Path(dir.toString()), SystemFileSystem) { Room.databaseBuilder<PrefsDatabase>(name = it) }
            var container: AppContainer? = null
            var model: GameViewModel? = null
            try {
                container = appContainer(database)
                val registry = container.windowRegistryFactory.create()
                val client = ScriptedClient(container.warlockClientFactory.createClient(registry, NetworkSocket(Dispatchers.Default)))
                val gameState = GameState()
                val published = CompletableDeferred<Unit>()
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
                    published.complete(Unit)
                    // Cancelled after the replacement is published, so the release after it never runs.
                    awaitCancellation()
                }
                runBlocking { container.gameViewModelFactory.connect(client, "key", registry, gameState, reconnect = reconnect) }
                val oldModel = assertIs<GameScreen.ConnectedGameState>(gameState.screen).viewModel
                oldModel.reconnect()
                runBlocking { withTimeout(5_000) { published.await() } }
                val replacement = assertIs<GameScreen.ConnectedGameState>(gameState.screen).viewModel
                model = replacement
                assertNotSame(oldModel, replacement)

                oldModel.viewModelScope.cancel()
                runBlocking { withTimeout(5_000) { gameState.awaitRetirements() } }

                assertTrue(client.closed, "the cancelled reconnect must release the old client before retirement")
            } finally {
                model?.let { runBlocking { it.close() } }
                closeContainer(container)
                database.close()
                dir.toFile().deleteRecursively()
            }
        }

    /**
     * Two tabs on one character both restore the same saved arrangement and spots. Only the tab
     * that actually changed something may save; the untouched one, closing last, must not replay
     * the older copy it loaded over what the other tab has since stored.
     */
    @Test
    fun `closing an untouched tab leaves another tab's saved arrangement and spots alone`() =
        runComposeUiTest {
            Dispatchers.setMain(edt)
            val dir = Files.createTempDirectory("warlock-dock-two-tabs")
            val database =
                openPrefsDatabase(Path(dir.toString()), SystemFileSystem) { Room.databaseBuilder<PrefsDatabase>(name = it) }
            var container: AppContainer? = null
            var moved: GameViewModel? = null
            var untouched: GameViewModel? = null
            try {
                container = appContainer(database)
                val seededLayout = seededLayoutWithLogons()
                val seededSpots =
                    DockSpotMemory()
                        .apply {
                            remember("thoughts", RememberedSpot(listOf("logons"), DockRegion.South, 0.5f))
                            remember("equipment", RememberedSpot(emptyList(), DockRegion.Center, 0.5f, detached = true))
                        }.encode()
                runBlocking {
                    container.characterSettingsRepository.save("char-1", DOCK_LAYOUT_KEY, seededLayout)
                    container.characterSettingsRepository.save("char-1", DOCK_SPOTS_KEY, seededSpots)
                }

                // A window the seeded arrangement does not name, announced detached: the untouched
                // tab's restore-time reconcile opens it in a window of its own, without bounds.
                val untouchedTab =
                    connectTab(container, windows = announcedWindows + info("equipment", WindowLocation.DETACHED))
                val movedTab = connectTab(container)
                untouched = untouchedTab
                moved = movedTab
                // Held for the whole test, so the untouched tab's automatic spot change is still
                // pending when it closes: the close-time flush is what must decline to write it.
                untouchedTab.dockSession.saveDebounce = 30.seconds
                movedTab.dockSession.saveDebounce = 20.milliseconds
                // Both tabs restore the same saved arrangement, so neither reconcile changes it: the
                // untouched tab's only claims on the records are the copy it loaded and the detached
                // pane its game had open, which the arrangement does not name.
                untouchedTab.openWindow("thoughts")
                untouchedTab.openWindow("logons")
                untouchedTab.openWindow("equipment")
                movedTab.openWindow("thoughts")
                movedTab.openWindow("logons")

                // The untouched tab restores first, so the copy it holds really is the older one.
                val shown = mutableStateOf<GameViewModel?>(untouchedTab)
                var dock: DockState? = null
                setContent {
                    shown.value?.let { model ->
                        val state = rememberGameDockState(model, trailingActions = { _, _ -> }, windowContent = { })
                        SideEffect { dock = state }
                    }
                }
                waitForIdle()
                waitUntil(timeoutMillis = 5_000) {
                    untouchedTab.dockSession.restoreFinished.isCompleted &&
                        !untouchedTab.dockSession.inProgrammaticLayout
                }
                // The restore-time reconcile opened the detached pane the arrangement does not
                // name; it has no bounds until the platform places its OS window.
                var detached: DockWindow? = null
                waitUntil(timeoutMillis = 5_000) {
                    detached = dock?.layout?.floatingWindows?.singleOrNull()
                    detached != null
                }
                assertNull(assertNotNull(detached).bounds)
                assertNull(untouchedTab.dockSession.spots.peek("equipment"), "the restore must consume its spot")

                shown.value = movedTab
                waitForIdle()
                waitUntil(timeoutMillis = 5_000) {
                    movedTab.dockSession.restoreFinished.isCompleted &&
                        !movedTab.dockSession.inProgrammaticLayout
                }
                waitUntil(timeoutMillis = 5_000) { dock?.isOpen(DockableId("thoughts")) == true }
                waitUntil(timeoutMillis = 5_000) { dock?.isOpen(DockableId("logons")) == true }

                // The competing write is the user's own move through the dock API, not a reconcile:
                // send the pane the seeded arrangement put on the right into the centre band.
                runOnIdle { assertNotNull(dock).dock(DockableId("thoughts"), DockTarget.Root(), DockRegion.North) }
                waitForIdle()
                // Closing another window gives the tab a distinguishable spot too, so both records
                // are something the untouched tab must leave alone.
                runOnIdle { movedTab.closeWindow("logons") }
                waitForIdle()
                var savedSpots: String? = null
                waitUntil(timeoutMillis = 5_000) {
                    savedSpots = runBlocking { assertNotNull(container).characterSettingsRepository.get("char-1", DOCK_SPOTS_KEY) }
                    savedSpots != seededSpots && !movedTab.dockSession.hasPendingSave
                }
                val savedLayout = runBlocking { assertNotNull(container).characterSettingsRepository.get("char-1", DOCK_LAYOUT_KEY) }
                assertNotNull(savedLayout)
                assertTrue(savedLayout != seededLayout, "the changed tab must have stored its arrangement")
                assertEquals(
                    WindowLocation.CENTER.anchor,
                    savedAnchor(container, "thoughts"),
                    "the saved arrangement must hold the user's move",
                )
                assertTrue(assertNotNull(savedSpots).contains("logons"), "the closed window's spot must be in the saved spots")

                // The platform now places the detached pane the untouched tab opened during its
                // restore. That bounds change alone is not an edit: were it one, the tab's save
                // would replace the arrangement the moved tab just stored.
                val detachedId = assertNotNull(detached).id
                runOnIdle {
                    assertNotNull(untouchedTab.dockSession.state)
                        .setWindowBounds(detachedId, WindowBounds(40f, 50f, 520f, 400f))
                }
                waitForIdle()
                waitUntil(timeoutMillis = 5_000) { untouchedTab.dockSession.hasPendingSave }

                // The changed tab leaves first: what it stored is the state both assertions must see.
                shown.value = null
                waitForIdle()
                runBlocking { withTimeout(5_000) { movedTab.close() } }
                moved = null

                // The tab is still exactly as it restored: nothing the user did. Its close must
                // therefore leave the moved tab's arrangement and spots in storage, rather than
                // replaying the older copies - including the automatic spot change the restore and
                // the platform's placement left pending - over them.
                assertTrue(
                    untouchedTab.dockSession.hasPendingSave,
                    "the automatic spot change must still be pending when the untouched tab closes",
                )
                shown.value = null
                waitForIdle()
                runBlocking { withTimeout(5_000) { untouchedTab.close() } }
                untouched = null

                assertEquals(
                    savedLayout,
                    runBlocking { assertNotNull(container).characterSettingsRepository.get("char-1", DOCK_LAYOUT_KEY) },
                    "the untouched tab must not put its restored arrangement back",
                )
                assertEquals(
                    savedSpots,
                    runBlocking { assertNotNull(container).characterSettingsRepository.get("char-1", DOCK_SPOTS_KEY) },
                    "the untouched tab must not put its older spots back",
                )
            } finally {
                untouched?.let { runBlocking { it.close() } }
                moved?.let { runBlocking { it.close() } }
                closeContainer(container)
                database.close()
                dir.toFile().deleteRecursively()
            }
        }

    /**
     * A spot change the restore made stays automatic: the user's resize makes the arrangement
     * theirs to replace, but must not promote the spot set waiting beside it over a newer record.
     */
    @Test
    fun `a user resize does not promote a pending automatic spot change`() =
        runComposeUiTest {
            Dispatchers.setMain(edt)
            val dir = Files.createTempDirectory("warlock-dock-spot-policy")
            val database =
                openPrefsDatabase(Path(dir.toString()), SystemFileSystem) { Room.databaseBuilder<PrefsDatabase>(name = it) }
            var container: AppContainer? = null
            var model: GameViewModel? = null
            try {
                container = appContainer(database)
                val seededLayout = seededLayoutWithLogons()
                val seededSpots =
                    DockSpotMemory()
                        .apply { remember("equipment", RememberedSpot(emptyList(), DockRegion.Center, 0.5f, detached = true)) }
                        .encode()
                runBlocking {
                    container.characterSettingsRepository.save("char-1", DOCK_LAYOUT_KEY, seededLayout)
                    container.characterSettingsRepository.save("char-1", DOCK_SPOTS_KEY, seededSpots)
                }
                // The restore opens this window at the spot it remembers, spending it automatically.
                val tab = connectTab(container, windows = announcedWindows + info("equipment", WindowLocation.DETACHED))
                model = tab
                // Held for the whole test, so the automatic spot change is still pending at the close.
                tab.dockSession.saveDebounce = 30.seconds
                tab.openWindow("thoughts")
                tab.openWindow("logons")
                tab.openWindow("equipment")

                var dock: DockState? = null
                setContent {
                    val state = rememberGameDockState(tab, trailingActions = { _, _ -> }, windowContent = { })
                    SideEffect { dock = state }
                }
                waitForIdle()
                waitUntil(timeoutMillis = 5_000) {
                    tab.dockSession.restoreFinished.isCompleted && !tab.dockSession.inProgrammaticLayout
                }
                var detached: DockWindow? = null
                waitUntil(timeoutMillis = 5_000) {
                    detached = dock?.layout?.floatingWindows?.singleOrNull()
                    detached != null
                }
                assertNull(tab.dockSession.spots.peek("equipment"), "the restore must consume its spot")

                // What another tab's save leaves in storage while this one holds its restore.
                val newerLayout = seededLayout()
                val newerSpots =
                    DockSpotMemory()
                        .apply { remember("logons", RememberedSpot(listOf("thoughts"), DockRegion.South, 0.5f)) }
                        .encode()
                runBlocking {
                    container.characterSettingsRepository.save("char-1", DOCK_LAYOUT_KEY, newerLayout)
                    container.characterSettingsRepository.save("char-1", DOCK_SPOTS_KEY, newerSpots)
                }

                // The platform places the pane: automatic, and its spot change waits out the debounce.
                val detachedId = assertNotNull(detached).id
                runOnIdle {
                    assertNotNull(tab.dockSession.state)
                        .setWindowBounds(detachedId, WindowBounds(40f, 50f, 520f, 400f))
                }
                waitForIdle()
                waitUntil(timeoutMillis = 5_000) { tab.dockSession.hasPendingSave }

                // The user resizes it: this arrangement is theirs to replace, the pending spot is not.
                val resized = WindowBounds(80f, 90f, 640f, 480f)
                runOnIdle { assertNotNull(tab.dockSession.state).setWindowBounds(detachedId, resized) }
                waitForIdle()
                runBlocking { withTimeout(5_000) { tab.close() } }
                model = null

                assertEquals(
                    newerSpots,
                    runBlocking { assertNotNull(container).characterSettingsRepository.get("char-1", DOCK_SPOTS_KEY) },
                    "the automatic spot change must not replace the newer record",
                )
                val stored = assertNotNull(savedLayout(container))
                assertTrue(stored != newerLayout, "the user's resize must persist")
                assertEquals(
                    resized,
                    assertNotNull(
                        DockingPersistence.decode(stored).windows.singleOrNull { it.id == detachedId.value },
                        "the resized pane must be in the saved arrangement",
                    ).bounds,
                )
            } finally {
                model?.let { runBlocking { it.close() } }
                closeContainer(container)
                database.close()
                dir.toFile().deleteRecursively()
            }
        }

    /**
     * A sidebar close can land just before a tab switch disposes the reconciliation collector.
     * Closing the background tab then has only its old dock tree, so the close must reconcile the
     * live open list itself; the spot it records is the user's, replacing the newer record.
     */
    @Test
    fun `a sidebar close before the tab switch is kept by the background tab's close`() =
        runComposeUiTest {
            Dispatchers.setMain(edt)
            val dir = Files.createTempDirectory("warlock-dock-user-spot")
            val database =
                openPrefsDatabase(Path(dir.toString()), SystemFileSystem) { Room.databaseBuilder<PrefsDatabase>(name = it) }
            var container: AppContainer? = null
            var model: GameViewModel? = null
            try {
                container = appContainer(database)
                val seededSpots =
                    DockSpotMemory()
                        .apply { remember("room", RememberedSpot(listOf("logons"), DockRegion.South, 0.5f)) }
                        .encode()
                runBlocking {
                    container.characterSettingsRepository.save("char-1", DOCK_LAYOUT_KEY, seededLayoutWithLogons())
                    container.characterSettingsRepository.save("char-1", DOCK_SPOTS_KEY, seededSpots)
                }
                val tab = connectTab(container)
                model = tab
                tab.dockSession.saveDebounce = 30.seconds
                tab.openWindow("thoughts")
                tab.openWindow("logons")

                val shown = mutableStateOf<GameViewModel?>(tab)
                var dock: DockState? = null
                setContent {
                    shown.value?.let { active ->
                        val state = rememberGameDockState(active, trailingActions = { _, _ -> }, windowContent = { })
                        SideEffect { dock = state }
                    }
                }
                waitForIdle()
                waitUntil(timeoutMillis = 5_000) {
                    tab.dockSession.restoreFinished.isCompleted && !tab.dockSession.inProgrammaticLayout
                }
                waitUntil(timeoutMillis = 5_000) { dock?.isOpen(DockableId("thoughts")) == true }
                // What another tab's save leaves in storage while this one holds its restore.
                val newerSpots =
                    DockSpotMemory()
                        .apply { remember("room", RememberedSpot(listOf("thoughts"), DockRegion.North, 0.5f)) }
                        .encode()
                runBlocking { assertNotNull(container).characterSettingsRepository.save("char-1", DOCK_SPOTS_KEY, newerSpots) }

                // No yield between the sidebar close and the switch, so the collector is disposed
                // before it can reconcile the change.
                runOnIdle {
                    tab.closeWindow("thoughts")
                    shown.value = null
                }
                waitForIdle()
                assertTrue(
                    dock?.isOpen(DockableId("thoughts")) == true,
                    "the fixture must reach the close with the collector's reconcile still undone",
                )
                runBlocking { withTimeout(5_000) { tab.close() } }
                model = null

                val stored =
                    assertNotNull(runBlocking { assertNotNull(container).characterSettingsRepository.get("char-1", DOCK_SPOTS_KEY) })
                assertTrue(stored != newerSpots, "the user's close must replace the newer record")
                assertTrue(stored.contains("thoughts"), "the closed pane's spot must be saved")
            } finally {
                model?.let { runBlocking { it.close() } }
                closeContainer(container)
                database.close()
                dir.toFile().deleteRecursively()
            }
        }

    /**
     * Both close handlers remove their pane before reconcile can see it - the dock button's
     * `canClose` and a floating window's own close - so each records the spot itself, as the user's
     * replacing change, over the newer set another tab saved.
     */
    @Test
    fun `both close handlers record their pane's spot over another tab's newer one`() =
        runComposeUiTest {
            Dispatchers.setMain(edt)
            val dir = Files.createTempDirectory("warlock-dock-close-handlers")
            val database =
                openPrefsDatabase(Path(dir.toString()), SystemFileSystem) { Room.databaseBuilder<PrefsDatabase>(name = it) }
            var container: AppContainer? = null
            var model: GameViewModel? = null
            try {
                container = appContainer(database)
                runBlocking {
                    container.characterSettingsRepository.save("char-1", DOCK_LAYOUT_KEY, seededLayoutWithLogons())
                }
                val tab = connectTab(container)
                model = tab
                tab.openWindow("thoughts")
                tab.openWindow("logons")
                var dock: DockState? = null
                setContent {
                    val state = rememberGameDockState(tab, trailingActions = { _, _ -> }, windowContent = { })
                    SideEffect { dock = state }
                }
                waitForIdle()
                waitUntil(timeoutMillis = 5_000) {
                    tab.dockSession.restoreFinished.isCompleted && !tab.dockSession.inProgrammaticLayout
                }
                val newerSpots =
                    DockSpotMemory().apply { remember("room", RememberedSpot(listOf("logons"), DockRegion.North, 0.5f)) }.encode()
                runBlocking { assertNotNull(container).characterSettingsRepository.save("char-1", DOCK_SPOTS_KEY, newerSpots) }

                runOnIdle {
                    // The dock button: canClose records, then the library removes the pane.
                    runBlocking { assertNotNull(dock).registry[DockableId("thoughts")]?.canClose?.invoke() }
                    assertNotNull(dock).undock(DockableId("thoughts"))
                    // A floating window's close: its panes go with the window before reconcile runs.
                    detachWindow(assertNotNull(dock), "logons")
                    val floating = assertNotNull(dock).layout.floatingWindows
                    val windowId = floating.single().id
                    tab.closeWindow("logons")
                    tab.dockSession.recordUserCloseOfWindow(assertNotNull(dock), windowId)
                    assertNotNull(tab.dockSession.spots.peek("logons"), "the floating pane's spot must be recorded")
                    assertNotNull(dock).closeWindow(windowId)
                }
                waitForIdle()
                runBlocking { withTimeout(5_000) { tab.close() } }
                model = null

                val stored =
                    assertNotNull(runBlocking { assertNotNull(container).characterSettingsRepository.get("char-1", DOCK_SPOTS_KEY) })
                assertTrue(stored != newerSpots, "the user's closes must replace the newer record")
                assertTrue(stored.contains("thoughts"), "the dock button's pane spot must be saved")
                assertTrue(stored.contains("logons"), "the floating window's pane spot must be saved")
            } finally {
                model?.let { runBlocking { it.close() } }
                closeContainer(container)
                database.close()
                dir.toFile().deleteRecursively()
            }
        }

    /**
     * The untouched tab's debounced save, not its close, must decline here: its restore spent a
     * spot, the platform's placement captures that change, and storage holds newer records by then.
     */
    @Test
    fun `an untouched tab's debounced save leaves another tab's newer records alone`() =
        runComposeUiTest {
            Dispatchers.setMain(edt)
            val dir = Files.createTempDirectory("warlock-dock-debounce-conflict")
            val database =
                openPrefsDatabase(Path(dir.toString()), SystemFileSystem) { Room.databaseBuilder<PrefsDatabase>(name = it) }
            var container: AppContainer? = null
            var model: GameViewModel? = null
            try {
                container = appContainer(database)
                val seededLayout = seededLayoutWithLogons()
                val seededSpots =
                    DockSpotMemory()
                        .apply { remember("equipment", RememberedSpot(emptyList(), DockRegion.Center, 0.5f, detached = true)) }
                        .encode()
                runBlocking {
                    container.characterSettingsRepository.save("char-1", DOCK_LAYOUT_KEY, seededLayout)
                    container.characterSettingsRepository.save("char-1", DOCK_SPOTS_KEY, seededSpots)
                }
                val tab = connectTab(container, windows = announcedWindows + info("equipment", WindowLocation.DETACHED))
                model = tab
                tab.dockSession.saveDebounce = 20.milliseconds
                tab.openWindow("thoughts")
                tab.openWindow("logons")
                tab.openWindow("equipment")

                var dock: DockState? = null
                setContent {
                    val state = rememberGameDockState(tab, trailingActions = { _, _ -> }, windowContent = { })
                    SideEffect { dock = state }
                }
                waitForIdle()
                waitUntil(timeoutMillis = 5_000) {
                    tab.dockSession.restoreFinished.isCompleted && !tab.dockSession.inProgrammaticLayout
                }
                var detached: DockWindow? = null
                waitUntil(timeoutMillis = 5_000) {
                    detached = dock?.layout?.floatingWindows?.singleOrNull()
                    detached != null
                }
                assertNull(tab.dockSession.spots.peek("equipment"), "the restore must consume its spot")

                // What another tab's save leaves in storage before the automatic change is written.
                val newerLayout = seededLayout()
                val newerSpots =
                    DockSpotMemory()
                        .apply { remember("logons", RememberedSpot(listOf("thoughts"), DockRegion.South, 0.5f)) }
                        .encode()
                runBlocking {
                    container.characterSettingsRepository.save("char-1", DOCK_LAYOUT_KEY, newerLayout)
                    container.characterSettingsRepository.save("char-1", DOCK_SPOTS_KEY, newerSpots)
                }

                // The platform places the pane: the layout change that captures the spent spot.
                val detachedId = assertNotNull(detached).id
                runOnIdle {
                    assertNotNull(tab.dockSession.state)
                        .setWindowBounds(detachedId, WindowBounds(40f, 50f, 520f, 400f))
                }
                waitForIdle()
                waitUntil(timeoutMillis = 5_000) { tab.dockSession.hasPendingSave }
                waitUntil(timeoutMillis = 5_000) { !tab.dockSession.hasPendingSave }

                assertEquals(newerLayout, savedLayout(container), "the automatic change must not replace the arrangement")
                assertEquals(
                    newerSpots,
                    runBlocking { assertNotNull(container).characterSettingsRepository.get("char-1", DOCK_SPOTS_KEY) },
                    "the automatic change must not replace the spots",
                )
            } finally {
                model?.let { runBlocking { it.close() } }
                closeContainer(container)
                database.close()
                dir.toFile().deleteRecursively()
            }
        }

    /**
     * A pane the restore opened detached has no bounds until the platform places its OS window.
     * That placement is automatic, but a resize the user makes afterwards is an edit: the exemption
     * must expire at the placement, or the conditional write would drop the resize in favour of the
     * older arrangement this tab restored while another tab was saving a newer one.
     */
    @Test
    fun `a resize of a detached pane after its first placement persists over another tab's save`() =
        runComposeUiTest {
            Dispatchers.setMain(edt)
            val dir = Files.createTempDirectory("warlock-dock-detached-resize")
            val database =
                openPrefsDatabase(Path(dir.toString()), SystemFileSystem) { Room.databaseBuilder<PrefsDatabase>(name = it) }
            var container: AppContainer? = null
            var moved: GameViewModel? = null
            var resized: GameViewModel? = null
            try {
                container = appContainer(database)
                val seededLayout = seededLayoutWithLogons()
                runBlocking { container.characterSettingsRepository.save("char-1", DOCK_LAYOUT_KEY, seededLayout) }

                // The tab under test restores first, with a window the arrangement does not name
                // announced detached: its restore-time reconcile opens it without bounds.
                val resizingTab =
                    connectTab(container, windows = announcedWindows + info("equipment", WindowLocation.DETACHED))
                val movedTab = connectTab(container)
                resized = resizingTab
                moved = movedTab
                // Long enough that a capture's wait is observable, short enough to let it run.
                resizingTab.dockSession.saveDebounce = 500.milliseconds
                movedTab.dockSession.saveDebounce = 20.milliseconds
                resizingTab.openWindow("thoughts")
                resizingTab.openWindow("logons")
                resizingTab.openWindow("equipment")
                movedTab.openWindow("thoughts")
                movedTab.openWindow("logons")

                val shown = mutableStateOf<GameViewModel?>(resizingTab)
                var dock: DockState? = null
                setContent {
                    shown.value?.let { model ->
                        val state = rememberGameDockState(model, trailingActions = { _, _ -> }, windowContent = { })
                        SideEffect { dock = state }
                    }
                }
                waitForIdle()
                waitUntil(timeoutMillis = 5_000) {
                    resizingTab.dockSession.restoreFinished.isCompleted &&
                        !resizingTab.dockSession.inProgrammaticLayout
                }
                var detached: DockWindow? = null
                waitUntil(timeoutMillis = 5_000) {
                    detached = dock?.layout?.floatingWindows?.singleOrNull()
                    detached != null
                }
                assertNull(assertNotNull(detached).bounds)

                // The other tab stores a newer arrangement while this one still holds its restore.
                shown.value = movedTab
                waitForIdle()
                waitUntil(timeoutMillis = 5_000) {
                    movedTab.dockSession.restoreFinished.isCompleted &&
                        !movedTab.dockSession.inProgrammaticLayout
                }
                waitUntil(timeoutMillis = 5_000) { dock?.isOpen(DockableId("thoughts")) == true }
                waitUntil(timeoutMillis = 5_000) { dock?.isOpen(DockableId("logons")) == true }
                runOnIdle { assertNotNull(dock).dock(DockableId("thoughts"), DockTarget.Root(), DockRegion.North) }
                waitForIdle()
                var newerLayout: String? = null
                waitUntil(timeoutMillis = 5_000) {
                    newerLayout = runBlocking { savedLayout(container) }
                    newerLayout != seededLayout && !movedTab.dockSession.hasPendingSave
                }
                assertNotNull(newerLayout)

                // The platform places the pane the restore opened. That is not an edit, so it must
                // leave the newer arrangement alone.
                shown.value = resizingTab
                waitForIdle()
                val detachedId = assertNotNull(detached).id
                runOnIdle {
                    assertNotNull(resizingTab.dockSession.state)
                        .setWindowBounds(detachedId, WindowBounds(40f, 50f, 520f, 400f))
                }
                waitForIdle()
                waitUntil(timeoutMillis = 5_000) { resizingTab.dockSession.hasPendingSave }
                waitUntil(timeoutMillis = 5_000) { !resizingTab.dockSession.hasPendingSave }
                assertEquals(
                    newerLayout,
                    runBlocking { savedLayout(container) },
                    "the platform's placement must not replace the newer arrangement",
                )

                // The user resizes the pane afterwards. Keeping the exemption on the pane id would
                // classify this as automatic and let the conditional write drop it.
                val resizedBounds = WindowBounds(80f, 90f, 640f, 480f)
                runOnIdle {
                    assertNotNull(resizingTab.dockSession.state)
                        .setWindowBounds(detachedId, resizedBounds)
                }
                waitForIdle()
                waitUntil(timeoutMillis = 5_000) { resizingTab.dockSession.hasPendingSave }
                waitUntil(timeoutMillis = 5_000) { !resizingTab.dockSession.hasPendingSave }
                val resizedLayout = runBlocking { savedLayout(container) }
                assertNotNull(resizedLayout)
                assertTrue(resizedLayout != newerLayout, "a resize after placement must persist")
                assertEquals(
                    resizedBounds,
                    assertNotNull(
                        DockingPersistence.decode(resizedLayout).windows.singleOrNull { it.id == detachedId.value },
                        "the resized detached pane must be in the saved arrangement",
                    ).bounds,
                )

                shown.value = null
                waitForIdle()
                runBlocking { withTimeout(5_000) { resizingTab.close() } }
                resized = null

                assertEquals(
                    resizedLayout,
                    runBlocking { savedLayout(container) },
                    "the close must keep the user's resize rather than its restored copy",
                )
            } finally {
                resized?.let { runBlocking { it.close() } }
                moved?.let { runBlocking { it.close() } }
                closeContainer(container)
                database.close()
                dir.toFile().deleteRecursively()
            }
        }

    /**
     * Both tabs start before the character has a saved arrangement. The first tab's move creates the
     * record, and closing another window leaves it a spot as well; the untouched tab closing
     * afterwards must not put its defaults or its empty spot set over either.
     */
    @Test
    fun `an untouched tab that started without a saved layout leaves another tab's first save alone`() =
        runComposeUiTest {
            Dispatchers.setMain(edt)
            val dir = Files.createTempDirectory("warlock-dock-no-record")
            val database =
                openPrefsDatabase(Path(dir.toString()), SystemFileSystem) { Room.databaseBuilder<PrefsDatabase>(name = it) }
            var container: AppContainer? = null
            var moved: GameViewModel? = null
            var untouched: GameViewModel? = null
            try {
                container = appContainer(database)
                val untouchedTab = connectTab(container)
                val movedTab = connectTab(container, windows = announcedWindows + info("logons", WindowLocation.LEFT))
                untouched = untouchedTab
                moved = movedTab
                untouchedTab.dockSession.saveDebounce = 20.milliseconds
                movedTab.dockSession.saveDebounce = 20.milliseconds
                movedTab.openWindow("thoughts")
                movedTab.openWindow("logons")

                val shown = mutableStateOf<GameViewModel?>(untouchedTab)
                var dock: DockState? = null
                setContent {
                    shown.value?.let { model ->
                        val state = rememberGameDockState(model, trailingActions = { _, _ -> }, windowContent = { })
                        SideEffect { dock = state }
                    }
                }
                waitForIdle()
                waitUntil(timeoutMillis = 5_000) {
                    untouchedTab.dockSession.restoreFinished.isCompleted &&
                        !untouchedTab.dockSession.inProgrammaticLayout &&
                        runBlocking { assertNotNull(container).characterSettingsRepository.get("char-1", DOCK_LAYOUT_KEY) } == null
                }

                shown.value = movedTab
                waitForIdle()
                waitUntil(timeoutMillis = 5_000) {
                    movedTab.dockSession.restoreFinished.isCompleted &&
                        !movedTab.dockSession.inProgrammaticLayout
                }
                waitUntil(timeoutMillis = 5_000) { dock?.isOpen(DockableId("thoughts")) == true }
                waitUntil(timeoutMillis = 5_000) { dock?.isOpen(DockableId("logons")) == true }

                // The user's own move, which is the first arrangement this character ever had.
                runOnIdle { assertNotNull(dock).dock(DockableId("thoughts"), DockTarget.Root(), DockRegion.East) }
                waitForIdle()
                // Closing the other window leaves this tab a distinguishable spot as well as the
                // arrangement, so both records are something the untouched tab must leave alone.
                runOnIdle { movedTab.closeWindow("logons") }
                waitForIdle()
                var savedSpots: String? = null
                waitUntil(timeoutMillis = 5_000) {
                    savedSpots = runBlocking { assertNotNull(container).characterSettingsRepository.get("char-1", DOCK_SPOTS_KEY) }
                    savedSpots != null && !movedTab.dockSession.hasPendingSave
                }
                assertTrue(
                    assertNotNull(savedSpots).contains("logons"),
                    "the closed window's spot must be the record this tab saved",
                )
                val saved = runBlocking { assertNotNull(container).characterSettingsRepository.get("char-1", DOCK_LAYOUT_KEY) }
                assertNotNull(saved)

                // The changed tab leaves first; the untouched one still shows the defaults and closes
                // last, with nothing new to say about either record the move created.
                shown.value = null
                waitForIdle()
                runBlocking { withTimeout(5_000) { movedTab.close() } }
                moved = null
                runBlocking { withTimeout(5_000) { untouchedTab.close() } }
                untouched = null

                assertEquals(
                    saved,
                    runBlocking { assertNotNull(container).characterSettingsRepository.get("char-1", DOCK_LAYOUT_KEY) },
                    "the untouched tab must not write its defaults over the first saved arrangement",
                )
                assertEquals(
                    savedSpots,
                    runBlocking { assertNotNull(container).characterSettingsRepository.get("char-1", DOCK_SPOTS_KEY) },
                    "the untouched tab must not put its empty spots back",
                )
                assertEquals(
                    WindowLocation.RIGHT.anchor,
                    savedAnchor(container, "thoughts"),
                    "the first tab's move must still be what storage holds",
                )
            } finally {
                untouched?.let { runBlocking { it.close() } }
                moved?.let { runBlocking { it.close() } }
                closeContainer(container)
                database.close()
                dir.toFile().deleteRecursively()
            }
        }

    /**
     * A settings write that fails is reported, not thrown, so the debounced save cannot tell from a
     * returned call whether it landed. The change has to stay pending, or the close flush skips the
     * retry and the user's last move never reaches a store that has recovered.
     */
    @Test
    fun `a failed debounced save is written by the close once storage recovers`() =
        runComposeUiTest {
            Dispatchers.setMain(edt)
            val dir = Files.createTempDirectory("warlock-dock-failed-save")
            val database =
                openPrefsDatabase(Path(dir.toString()), SystemFileSystem) { Room.databaseBuilder<PrefsDatabase>(name = it) }
            var container: AppContainer? = null
            var model: GameViewModel? = null
            try {
                container = appContainer(database)
                val gameModel = connectTab(container)
                model = gameModel
                gameModel.dockSession.saveDebounce = 20.milliseconds
                gameModel.openWindow("thoughts")

                var dock: DockState? = null
                setContent {
                    val state = rememberGameDockState(gameModel, trailingActions = { _, _ -> }, windowContent = { })
                    SideEffect { dock = state }
                }
                waitForIdle()
                waitUntil(timeoutMillis = 5_000) {
                    gameModel.dockSession.restoreFinished.isCompleted &&
                        !gameModel.dockSession.inProgrammaticLayout
                }
                waitUntil(timeoutMillis = 5_000) { dock?.isOpen(DockableId("thoughts")) == true }

                // The disk stops accepting settings writes: the statement fails, the app is told.
                runBlocking {
                    database.useWriterConnection { connection ->
                        connection.usePrepared(FAIL_SETTINGS_WRITES) { statement -> statement.step() }
                    }
                }
                runOnIdle { assertNotNull(dock).dock(DockableId("thoughts"), DockTarget.Root(), DockRegion.East) }
                waitForIdle()
                waitUntil(timeoutMillis = 5_000) {
                    assertNotNull(container).settingsProblems.current.value != null
                }

                // Storage recovers before the tab closes, so the flush can retry what was dropped.
                runBlocking {
                    database.useWriterConnection { connection ->
                        connection.usePrepared("DROP TRIGGER fail_character_setting_writes") { statement -> statement.step() }
                    }
                }
                runBlocking { withTimeout(5_000) { gameModel.close() } }
                model = null

                assertEquals(
                    WindowLocation.RIGHT.anchor,
                    savedAnchor(container, "thoughts"),
                    "the close must write the move the failed debounce dropped",
                )
            } finally {
                model?.let { runBlocking { it.close() } }
                closeContainer(container)
                database.close()
                dir.toFile().deleteRecursively()
            }
        }

    /**
     * The dock session is the only retry owner for the layout: a move whose write failed may be
     * retried while it is still the arrangement the user sees, but not after they have moved back to
     * the stored layout. The failure happens in the debounced writer itself, as on a real disk, and
     * closing used to flush a separate writer that still held that superseded move, putting it back
     * over the undo. With no second owner, the close after storage recovers leaves the stored
     * arrangement exactly as it was.
     */
    @Test
    fun `a failed move the user undid is not replayed when the tab closes after storage recovers`() =
        runComposeUiTest {
            Dispatchers.setMain(edt)
            val dir = Files.createTempDirectory("warlock-dock-failed-undo")
            val database =
                openPrefsDatabase(Path(dir.toString()), SystemFileSystem) { Room.databaseBuilder<PrefsDatabase>(name = it) }
            var container: AppContainer? = null
            var model: GameViewModel? = null
            try {
                container = appContainer(database)
                val gameModel = connectTab(container)
                model = gameModel
                // Short enough that the moves below are written by the debounced save itself.
                gameModel.dockSession.saveDebounce = 20.milliseconds
                gameModel.openWindow("thoughts")

                var dock: DockState? = null
                setContent {
                    val state = rememberGameDockState(gameModel, trailingActions = { _, _ -> }, windowContent = { })
                    SideEffect { dock = state }
                }
                waitForIdle()
                waitUntil(timeoutMillis = 5_000) {
                    gameModel.dockSession.restoreFinished.isCompleted &&
                        !gameModel.dockSession.inProgrammaticLayout
                }
                waitUntil(timeoutMillis = 5_000) { dock?.isOpen(DockableId("thoughts")) == true }

                // The user's own move, stored: this exact arrangement is the one they return to.
                runOnIdle { assertNotNull(dock).dock(DockableId("thoughts"), DockTarget.Root(), DockRegion.East) }
                waitForIdle()
                waitUntil(timeoutMillis = 5_000) { runBlocking { savedLayout(container) } != null }
                waitUntil(timeoutMillis = 5_000) {
                    runBlocking { savedAnchor(container, "thoughts") } == WindowLocation.RIGHT.anchor &&
                        !gameModel.dockSession.hasPendingSave
                }
                val stored = assertNotNull(savedLayout(container), "the move must have been stored")

                // The disk stops accepting settings writes: the next move cannot be stored.
                runBlocking {
                    database.useWriterConnection { connection ->
                        connection.usePrepared(FAIL_SETTINGS_WRITES) { statement -> statement.step() }
                    }
                }
                runOnIdle { assertNotNull(dock).dock(DockableId("thoughts"), DockTarget.Root(), DockRegion.West) }
                waitForIdle()
                // The move's own debounced save fails, so the change stays pending for a retry.
                waitUntil(timeoutMillis = 5_000) { assertNotNull(container).settingsProblems.current.value != null }
                waitUntil(timeoutMillis = 5_000) { gameModel.dockSession.hasPendingSave }
                val failedMove = DockingPersistence.encode(assertNotNull(dock).captureLayout())
                assertTrue(failedMove != stored, "the failed move must be a different arrangement")

                // The user undoes the move, back to exactly the stored layout: restoring the stored
                // payload is how this fixture guarantees "exactly".
                runOnIdle {
                    val current = assertNotNull(dock)
                    current.restoreLayout(
                        DockingPersistence.decode(stored),
                        mergeFloatingWindows = !platformDockCapabilities.floatingWindows,
                    )
                    assertEquals(stored, DockingPersistence.encode(current.captureLayout()), "the undo must be the stored arrangement")
                    // Held from here, so the undo's own debounced save cannot write it before the
                    // close: only the close's flush may reach storage, or this test could pass on a
                    // close that skips the layout write because the debounce already replaced the
                    // failed payload the old writer still held.
                    edt.hold()
                }
                waitForIdle()
                // Storage recovers only once the undo can no longer write itself, so the interval
                // between recovery and the close is the same gate the close's flush is under.
                runBlocking {
                    database.useWriterConnection { connection ->
                        connection.usePrepared("DROP TRIGGER fail_character_setting_writes") { statement -> statement.step() }
                    }
                }

                val closing = CompletableDeferred<Unit>()
                CoroutineScope(Dispatchers.Default).launch {
                    gameModel.close()
                    closing.complete(Unit)
                }
                // The flush has run and cancelled the dock scope before any undo debounce could:
                // releasing the thread now cannot let a second writer reach storage.
                waitUntil(timeoutMillis = 5_000) {
                    gameModel.dockSession.scope.coroutineContext[Job]
                        ?.isCancelled == true
                }
                edt.release()
                runBlocking { withTimeout(5_000) { closing.await() } }
                model = null

                assertEquals(
                    WindowLocation.RIGHT.anchor,
                    savedAnchor(container, "thoughts"),
                    "closing must leave the arrangement the user returned to, not the failed move",
                )
                assertEquals(
                    stored,
                    savedLayout(container),
                    "closing must leave the stored arrangement intact, not replay the failed move",
                )
            } finally {
                // Release first: the close below waits for the dock's own (UI-dispatched) scope.
                edt.release()
                model?.let { runBlocking { it.close() } }
                closeContainer(container)
                database.close()
                dir.toFile().deleteRecursively()
            }
        }

    /**
     * A layout write can land while the spots write beside it fails. Storage holds that arrangement
     * then, so the session has to know it does: when the user returns to the earlier arrangement and
     * closes the tab, the close must write the undo instead of skipping it as already stored and
     * leaving the orphaned move behind. The spots that never landed are still owed, and the close
     * retries them once storage has recovered.
     */
    @Test
    fun `a layout written before its failed spots is replaced by the undo the close writes`() =
        runComposeUiTest {
            Dispatchers.setMain(edt)
            val dir = Files.createTempDirectory("warlock-dock-failed-spots")
            val database =
                openPrefsDatabase(Path(dir.toString()), SystemFileSystem) { Room.databaseBuilder<PrefsDatabase>(name = it) }
            var container: AppContainer? = null
            var model: GameViewModel? = null
            try {
                container = appContainer(database)
                val seeded = seededLayout()
                runBlocking { container.characterSettingsRepository.save("char-1", DOCK_LAYOUT_KEY, seeded) }
                val gameModel = connectTab(container)
                model = gameModel
                // Short enough that the change below is written by the debounced save itself.
                gameModel.dockSession.saveDebounce = 20.milliseconds
                gameModel.openWindow("thoughts")

                var dock: DockState? = null
                setContent {
                    val state = rememberGameDockState(gameModel, trailingActions = { _, _ -> }, windowContent = { })
                    SideEffect { dock = state }
                }
                waitForIdle()
                waitUntil(timeoutMillis = 5_000) {
                    gameModel.dockSession.restoreFinished.isCompleted &&
                        !gameModel.dockSession.inProgrammaticLayout
                }
                waitUntil(timeoutMillis = 5_000) { dock?.isOpen(DockableId("thoughts")) == true }
                assertEquals(seeded, savedLayout(container), "the fixture must start from the seeded arrangement")

                // Only the spots insert fails: the arrangement written beside it still lands.
                runBlocking {
                    database.useWriterConnection { connection ->
                        connection.usePrepared(FAIL_DOCK_SPOTS_WRITES) { statement -> statement.step() }
                    }
                }
                // Closing the pane changes the arrangement and remembers where it was: one capture,
                // whose layout reaches storage and whose spots do not.
                runOnIdle { gameModel.closeWindow("thoughts") }
                waitForIdle()
                waitUntil(timeoutMillis = 5_000) { assertNotNull(container).settingsProblems.current.value != null }
                waitUntil(timeoutMillis = 5_000) { gameModel.dockSession.hasPendingSave }
                val moved = assertNotNull(savedLayout(container), "the layout beside the failed spots must have been stored")
                assertTrue(moved != seeded, "the orphaned move must be a different arrangement")

                // The user returns to the arrangement it held before.
                runOnIdle {
                    val current = assertNotNull(dock)
                    current.restoreLayout(
                        DockingPersistence.decode(seeded),
                        mergeFloatingWindows = !platformDockCapabilities.floatingWindows,
                    )
                    assertEquals(seeded, DockingPersistence.encode(current.captureLayout()), "the undo must be the seeded arrangement")
                    // Held from here, so the undo's debounce cannot write it: only the close's flush
                    // may, and it has to see that storage holds the orphaned move rather than the
                    // arrangement the user returned to.
                    edt.hold()
                }
                waitForIdle()
                // Storage recovers only once the undo can no longer write itself: the close's flush
                // is then the first writer allowed through.
                runBlocking {
                    database.useWriterConnection { connection ->
                        connection.usePrepared("DROP TRIGGER fail_dock_spots_writes") { statement -> statement.step() }
                    }
                }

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
                    savedLayout(container),
                    "closing must write back the arrangement the user returned to, not keep the orphaned move",
                )
                val spots =
                    assertNotNull(
                        runBlocking { assertNotNull(container).characterSettingsRepository.get("char-1", DOCK_SPOTS_KEY) },
                        "the close must retry the spots the failed write dropped",
                    )
                assertTrue(spots.contains("thoughts"), "the retried spots must hold the closed window")
            } finally {
                // Release first: the close below waits for the dock's own (UI-dispatched) scope.
                edt.release()
                model?.let { runBlocking { it.close() } }
                closeContainer(container)
                database.close()
                dir.toFile().deleteRecursively()
            }
        }

    /** A connected tab on the container's shared character, with its own client and registry. */
    private suspend fun connectTab(
        container: AppContainer,
        character: String? = "char-1",
        windows: List<WindowInfo> = announcedWindows,
    ): GameViewModel {
        val registry = container.windowRegistryFactory.create()
        val client =
            ScriptedClient(
                container.warlockClientFactory.createClient(registry, NetworkSocket(Dispatchers.Default)),
                character = character,
                windows = windows,
            )
        val gameState = GameState()
        container.gameViewModelFactory.connect(client, "key", registry, gameState)
        return assertIs<GameScreen.ConnectedGameState>(gameState.screen).viewModel
    }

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

    /**
     * Stops the container's own scope - initialization and the settings watchers run on it, and
     * [AppContainer.close] leaves it running - then closes the container, before the database it
     * uses is closed.
     */
    private fun closeContainer(container: AppContainer?) {
        container ?: return
        runBlocking {
            withContext(NonCancellable) {
                container.externalScope.coroutineContext[Job]?.cancelAndJoin()
                container.close()
            }
        }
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
        /** The windows the scripted game announces: main, and one the user can dock. */
        val announcedWindows: List<WindowInfo> =
            listOf(
                info("main", WindowLocation.CENTER),
                info("thoughts", WindowLocation.LEFT),
            )

        /** Every settings insert fails the way a failing disk does: reported to the app, not thrown. */
        const val FAIL_SETTINGS_WRITES =
            "CREATE TRIGGER fail_character_setting_writes BEFORE INSERT ON charactersetting " +
                "BEGIN SELECT RAISE(ABORT, 'Error code: 1034, message: disk I/O error'); END"

        /** Only the dock's spots insert fails, so the arrangement written beside it still lands. */
        const val FAIL_DOCK_SPOTS_WRITES =
            "CREATE TRIGGER fail_dock_spots_writes BEFORE INSERT ON charactersetting " +
                "WHEN NEW.\"key\" = '$DOCK_SPOTS_KEY' " +
                "BEGIN SELECT RAISE(ABORT, 'Error code: 1034, message: disk I/O error'); END"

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
