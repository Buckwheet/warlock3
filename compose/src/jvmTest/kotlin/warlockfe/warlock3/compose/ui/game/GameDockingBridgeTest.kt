package warlockfe.warlock3.compose.ui.game

import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.runComposeUiTest
import androidx.room3.Room
import com.seanproctor.docking.model.DockLayout
import com.seanproctor.docking.model.DockRegion
import com.seanproctor.docking.model.DockableId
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
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertSame

/**
 * The docking bridge runs on the connection's own scope so a tab switch must not disturb it: the
 * arrangement survives its UI leaving composition, and the debounced save still reaches storage.
 * Driven through [rememberGameDockState] and a real [GameViewModel] rather than a hand-built
 * [GameDockSession], so a bridge that cancelled its job on unmount would fail here.
 */
@OptIn(ExperimentalTestApi::class)
class GameDockingBridgeTest {
    /** The desktop UI thread, where the view model's main-dispatcher work runs. */
    private object Edt : CoroutineDispatcher() {
        override fun isDispatchNeeded(context: CoroutineContext): Boolean = !EventQueue.isDispatchThread()

        override fun dispatch(
            context: CoroutineContext,
            block: Runnable,
        ) = EventQueue.invokeLater(block)
    }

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
            Dispatchers.setMain(Edt)
            val dir = Files.createTempDirectory("warlock-dock-bridge")
            val database =
                openPrefsDatabase(Path(dir.toString()), SystemFileSystem) { Room.databaseBuilder<PrefsDatabase>(name = it) }
            try {
                val container = appContainer(database)
                val registry = container.windowRegistryFactory.create()
                val client = ScriptedClient(container.warlockClientFactory.createClient(registry, NetworkSocket(Dispatchers.Default)))
                val gameState = GameState()
                runBlocking { container.gameViewModelFactory.connect(client, "key", registry, gameState) }
                val viewModel = assertIs<GameScreen.ConnectedGameState>(gameState.screen).viewModel
                viewModel.openWindow("thoughts")

                val shown = mutableStateOf(true)
                var dock: DockState? = null
                setContent {
                    if (shown.value) {
                        val state =
                            rememberGameDockState(
                                viewModel = viewModel,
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
                runBlocking { viewModel.close() }
            } finally {
                database.close()
                dir.toFile().deleteRecursively()
            }
        }

    @AfterTest
    fun tearDown() = Dispatchers.resetMain()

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
