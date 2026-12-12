package warlockfe.warlock3.compose.ui.game

import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.runComposeUiTest
import com.seanproctor.docking.model.AnchorId
import com.seanproctor.docking.model.DockRegion
import com.seanproctor.docking.model.DockableId
import com.seanproctor.docking.model.DockableOptions
import com.seanproctor.docking.persistence.DockingPersistence
import com.seanproctor.docking.persistence.PersistedApplicationLayout
import com.seanproctor.docking.persistence.captureLayout
import com.seanproctor.docking.state.DockState
import com.seanproctor.docking.state.DockTarget
import com.seanproctor.docking.state.DockableSpec
import com.seanproctor.docking.ui.platformDockCapabilities
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import kotlinx.io.files.SystemFileSystem
import warlockfe.warlock3.compose.AppContainer
import warlockfe.warlock3.compose.GameConnection
import warlockfe.warlock3.compose.deleteTestDir
import warlockfe.warlock3.compose.model.GameScreen
import warlockfe.warlock3.compose.model.GameState
import warlockfe.warlock3.compose.testAppContainer
import warlockfe.warlock3.core.prefs.SettingsProblems
import warlockfe.warlock3.core.prefs.config.CharacterConfigStore
import warlockfe.warlock3.core.prefs.dao.WindowSettingsDao
import warlockfe.warlock3.core.prefs.models.WindowSettingsEntity
import warlockfe.warlock3.core.prefs.repositories.WindowSettingsRepository
import warlockfe.warlock3.core.window.WindowLocation
import warlockfe.warlock3.core.window.WindowRegistry
import java.nio.file.Files
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

/**
 * A tab remounting while its connection stays up must draw the arrangement it left on the first
 * frame. Everything the restore needs is already in memory - the character's windows were restored
 * in the earlier mount, and the tab group kept the layout - so the composition that creates the
 * [DockState] applies it synchronously, before any effect has run.
 *
 * The three inputs to that decision are covered one at a time: with any of them missing the
 * synchronous pass must not run and the async restore in the effect takes over, exactly as it does
 * on a first mount.
 */
@OptIn(ExperimentalTestApi::class)
class DockPreRestoreTest {
    private lateinit var dir: java.nio.file.Path

    @BeforeTest
    fun setUp() {
        dir = Files.createTempDirectory("dock-pre-restore-test")
        Dispatchers.setMain(Dispatchers.Unconfined)
    }

    @AfterTest
    fun tearDown() {
        Dispatchers.resetMain()
        deleteTestDir(dir)
    }

    /**
     * Starts a connected view model over [dir]'s own database, like a tab that was opened once
     * already; [_withRestoredRoom] then takes it through its own window restore.
     */
    private class Session(
        val container: AppContainer,
        val client: FakeWarlockClient,
        val viewModel: GameViewModel,
    ) {
        fun close() {
            runBlocking { viewModel.close() }
            container.externalScope.coroutineContext[Job]?.cancel()
        }
    }

    private suspend fun startSession(): Session {
        val container = testAppContainer(dir, Dispatchers.IO)
        val windowRegistry = container.windowRegistryFactory.create()
        val client = FakeWarlockClient(windowRegistry)
        val gameState = GameState()
        container.gameViewModelFactory.start(
            connection = GameConnection(client, windowRegistry, key = "key", reconnect = null),
            gameState = gameState,
        )
        return Session(
            container = container,
            client = client,
            viewModel = assertIs<GameScreen.ConnectedGameState>(gameState.screen).viewModel,
        )
    }

    /** Saves [ROOM] open, identifies the character, and waits for the earlier mount's restore. */
    private suspend fun Session.restoreRoom() {
        container.windowSettingRepository.openWindow(CHARACTER, ROOM)
        client.characterId.value = CHARACTER
        awaitWithin("the character's windows were never restored") { viewModel.isWindowsRestored }
        awaitWithin("the restored window never reached the dock's list") {
            viewModel.windowUiStates.value.any { it.name == ROOM }
        }
    }

    /** Polls a non-compose state past its asynchronous update, on the real dispatchers it runs on. */
    private fun awaitWithin(
        description: String,
        condition: () -> Boolean,
    ) {
        val deadline = System.currentTimeMillis() + 15_000
        while (!condition() && System.currentTimeMillis() < deadline) {
            Thread.sleep(10)
        }
        assertTrue(condition(), description)
    }

    /** The arrangement a previous mount left: [docked] placed in [region] beside main. */
    private fun cachedRoomArrangement(
        viewModel: GameViewModel,
        docked: String = ROOM,
        region: DockRegion = DockRegion.East,
    ): PersistedApplicationLayout {
        val state = DockState(initialLayout = gameDockLayout())
        val open = openGameWindows(viewModel.mainWindowUiState.value, viewModel.windowUiStates.value)
        reconcile(state, open, register(state), DockSpotMemory(), NoMirrorOrder)
        state.dock(DockableId(docked), DockTarget.OnDockable(DockableId(MAIN_WINDOW_NAME)), region, 0.25f)
        return state.captureLayout()
    }

    private fun register(state: DockState): (String, AnchorId?) -> Unit =
        { name, anchor ->
            val id = DockableId(name)
            if (state.registry[id]?.options?.anchor != anchor || !state.registry.isRegistered(id)) {
                state.registry.register(
                    DockableSpec(
                        id = id,
                        options =
                            DockableOptions(
                                closable = dockableIsClosable(name),
                                floatable = name != MAIN_WINDOW_NAME && platformDockCapabilities.floatingWindows,
                                anchor = anchor,
                            ),
                        title = { name },
                        content = {},
                    ),
                )
            }
        }

    /** What the composition saw on its first frame, before any effect ran. */
    private class FirstFrame(
        val encodedLayout: String,
        val dockableOpen: Boolean,
        val dockableAnchor: AnchorId?,
    )

    /**
     * Composes [rememberGameDockState] over [viewModel] and records the dock as it stands inside
     * the composition that creates it - frame 1, before `LaunchedEffect` bodies run.
     */
    private fun ComposeUiTest.composeDock(
        viewModel: GameViewModel,
        cachedLayout: PersistedApplicationLayout?,
        docked: String,
        mirrors: StateFlow<List<OpenGameWindow>> = MutableStateFlow(emptyList()),
    ): Pair<DockState, FirstFrame> {
        var composedState: DockState? = null
        var firstFrame: FirstFrame? = null
        var firstComposition = true
        setContent {
            val state =
                rememberGameDockState(
                    viewModel = viewModel,
                    trailingActions = { _, _ -> },
                    windowContent = { _ -> },
                    mirrors = mirrors,
                    cachedLayout = cachedLayout,
                )
            if (firstComposition) {
                firstComposition = false
                composedState = state
                firstFrame =
                    FirstFrame(
                        encodedLayout = DockingPersistence.encode(state.captureLayout()),
                        dockableOpen = state.isOpen(DockableId(docked)),
                        dockableAnchor =
                            state.layout.mainWindow.root
                                ?.let { currentAnchorOf(it, docked) },
                    )
            }
        }
        return composedState!! to firstFrame!!
    }

    @Test
    fun `the cached arrangement is already in the state on frame 1`() =
        runComposeUiTest {
            val session = startSession()
            try {
                session.restoreRoom()
                val cached = cachedRoomArrangement(session.viewModel)
                val (state, frame) = composeDock(session.viewModel, cached, ROOM)

                assertEquals(
                    DockingPersistence.encode(cached),
                    frame.encodedLayout,
                    "the composition that creates the dock must already hold the cached arrangement",
                )
                assertTrue(frame.dockableOpen, "the cached window must be docked on frame 1")
                assertEquals(
                    WindowLocation.RIGHT.anchor,
                    frame.dockableAnchor,
                    "the cached window must be in the area the cache put it in",
                )

                waitForIdle()
                assertTrue(state.isOpen(DockableId(ROOM)), "the warm layout must survive the effect")
                assertEquals(WindowLocation.RIGHT.anchor, currentAnchorOf(state.layout.mainWindow.root!!, ROOM))
            } finally {
                session.close()
            }
        }

    @Test
    fun `without a cached layout frame 1 keeps the default and the async restore runs`() =
        runComposeUiTest {
            val session = startSession()
            try {
                session.restoreRoom()
                val (state, frame) = composeDock(session.viewModel, cachedLayout = null, docked = ROOM)

                assertFalse(
                    frame.dockableOpen,
                    "there is nothing to pre-restore without a cached layout, so frame 1 must stay empty",
                )

                // The ordinary path still restores, once the effect runs.
                waitUntil(timeoutMillis = 15_000) { state.isOpen(DockableId(ROOM)) }
            } finally {
                session.close()
            }
        }

    @Test
    fun `without a connected character id frame 1 keeps the default and the async restore runs`() =
        runComposeUiTest {
            val session = startSession()
            try {
                session.restoreRoom()
                // The windows stay restored, but the connection no longer names a character: the
                // cache cannot be known to be anyone's, so the synchronous pass must stand down.
                session.client.characterId.value = null
                val cached = cachedRoomArrangement(session.viewModel)
                val (state, frame) = composeDock(session.viewModel, cached, ROOM)

                assertFalse(
                    frame.dockableOpen,
                    "an unnamed connection must not apply a cached arrangement on frame 1",
                )

                session.client.characterId.value = CHARACTER
                waitUntil(timeoutMillis = 15_000) {
                    state.isOpen(DockableId(ROOM)) &&
                        currentAnchorOf(state.layout.mainWindow.root!!, ROOM) == WindowLocation.RIGHT.anchor
                }
            } finally {
                session.close()
            }
        }

    @Test
    fun `while the window restore is pending frame 1 keeps the default and the async restore runs`() =
        runComposeUiTest {
            val mirror = mirrorOf(MIRROR, "A")
            val dao =
                GatedWindowSettingsDao(
                    WindowSettingsEntity(characterId = CHARACTER, name = ROOM, open = true),
                )
            val container = testAppContainer(dir, Dispatchers.IO)
            val windowRegistry = container.windowRegistryFactory.create()
            val client = FakeWarlockClient(windowRegistry)
            val viewModel =
                gatedViewModel(
                    container,
                    client,
                    windowRegistry,
                    WindowSettingsRepository(
                        dao,
                        CharacterConfigStore(dir.resolve("gated-config").toString(), SystemFileSystem),
                        SettingsProblems(dir.toString()),
                    ),
                )
            try {
                client.characterId.value = CHARACTER
                awaitWithin("the restore never asked for the character's saved windows") {
                    dao.requested.isCompleted
                }
                assertFalse(viewModel.isWindowsRestored, "the gated rows keep the restore pending")

                // A mirror is in the dock without being part of the gated window restore, so the
                // cache naming it is a difference the synchronous pass would show on frame 1.
                val cached = cachedRoomArrangement(viewModel, docked = MIRROR)
                val (state, frame) =
                    composeDock(viewModel, cached, MIRROR, MutableStateFlow(listOf(mirror)))

                assertFalse(
                    frame.dockableOpen,
                    "a restore that has not finished must not let a cached layout paint on frame 1",
                )

                dao.release.complete(Unit)
                waitUntil(timeoutMillis = 15_000) { state.isOpen(DockableId(MIRROR)) }
            } finally {
                runBlocking { viewModel.close() }
                container.externalScope.coroutineContext[Job]?.cancel()
            }
        }

    /**
     * A [GameViewModel] over [repository], wired like [GameViewModelFactory]'s own construction, so
     * a test can withhold the window rows the restore reads.
     */
    private fun gatedViewModel(
        container: AppContainer,
        client: FakeWarlockClient,
        windowRegistry: WindowRegistry,
        repository: WindowSettingsRepository,
    ): GameViewModel =
        GameViewModel(
            windowSettingsRepository = repository,
            client = client,
            macroRepository = container.macroRepository,
            variableRepository = container.variableRepository,
            presetRepository = container.presetRepository,
            scriptManager = container.scriptManagerFactory.create(),
            characterSettingsRepository = container.characterSettingsRepository,
            aliasRepository = container.aliasRepository,
            actionRepository = container.actionRepository,
            windowRegistry = windowRegistry,
            progressBarSettingRepository = container.progressBarSettingRepository,
            clientSettingRepository = container.clientSettings,
            commandHistoryRepository = container.commandHistoryRepository,
            connectionRepository = container.connectionRepository,
            mudScriptStore = container.mudScriptStore,
            ioDispatcher = container.ioDispatcher,
        )

    /** Window rows whose first observation parks until [release], so a restore can be held pending. */
    private class GatedWindowSettingsDao(
        private val row: WindowSettingsEntity,
    ) : WindowSettingsDao {
        val requested = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()

        override fun observeByCharacter(characterId: String): Flow<List<WindowSettingsEntity>> =
            flow {
                requested.complete(Unit)
                release.await()
                emitAll(flowOf(listOf(row).filter { it.characterId == characterId }))
            }

        override suspend fun getByCharacter(characterId: String) = error("not used")

        override suspend fun getByName(
            characterId: String,
            name: String,
        ): WindowSettingsEntity? = error("not used")

        override suspend fun deleteByCharacter(characterId: String) = error("not used")

        override suspend fun save(windowSettings: WindowSettingsEntity) = error("not used")

        override suspend fun openWindow(
            characterId: String,
            name: String,
        ) = error("not used")

        override suspend fun closeWindow(
            characterId: String,
            name: String,
        ) = error("not used")
    }

    private companion object {
        const val CHARACTER = "dr:grhim"
        const val ROOM = "room"
        const val MIRROR = "group-uberbar-1"
    }
}
