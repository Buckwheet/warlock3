package warlockfe.warlock3.compose.ui.game

import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.v2.runComposeUiTest
import com.seanproctor.docking.model.DockableId
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.Flow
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
 * A tab remounting must render its windows on the first frame: the composition reads the window
 * map, the preset styles and the open-window list before any effect or cold-flow collector has run.
 */
@OptIn(ExperimentalTestApi::class)
class Frame1HydrationTest {
    private lateinit var dir: java.nio.file.Path

    @BeforeTest
    fun setUp() {
        dir = Files.createTempDirectory("frame1-hydration-test")
        Dispatchers.setMain(Dispatchers.Unconfined)
    }

    @AfterTest
    fun tearDown() {
        Dispatchers.resetMain()
        deleteTestDir(dir)
    }

    /**
     * Starts a connected view model over [container]'s own database, so restoring a character's
     * saved windows goes through the same repository the docks read.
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

    @Test
    fun `the first composition reads the live window through the dockable content`() =
        runComposeUiTest {
            val session = startSession()
            try {
                var registeredDuringComposition = false
                var firstFrame: OpenGameWindow? = null
                var frameOnFirstComposition: OpenGameWindow? = null
                var firstComposition = true
                setContent {
                    val state =
                        rememberGameDockState(
                            viewModel = session.viewModel,
                            trailingActions = { _, _ -> },
                            windowContent = { window -> if (firstFrame == null) firstFrame = window },
                        )
                    if (firstComposition) {
                        firstComposition = false
                        val spec = state.registry[DockableId(MAIN_WINDOW_NAME)]
                        registeredDuringComposition = spec != null
                        // Read the window the way the dock library does, on the first composition:
                        // no effect, no collector, just the dockable's own lambdas.
                        if (spec != null) spec.content()
                        // Content lambdas recompose once the map's side effect fills it, so what
                        // this read saw is only frame 1 while we are still inside the composition.
                        frameOnFirstComposition = firstFrame
                    }
                }
                waitForIdle()

                assertTrue(
                    registeredDuringComposition,
                    "main is registered during composition, so its content can be read on frame 1",
                )
                assertEquals(
                    MAIN_WINDOW_NAME,
                    frameOnFirstComposition?.name,
                    "frame 1 content must already see the live window, before the map's side effect",
                )
            } finally {
                session.close()
            }
        }

    @Test
    fun `open windows and the restore flag are readable without collecting`() =
        runComposeUiTest {
            val session = startSession()
            val viewModel = session.viewModel
            try {
                // A saved window that differs from the flow's initial value: a lazily started or
                // permanently empty flow would keep reading emptyList() here.
                runBlocking { session.container.windowSettingRepository.openWindow(CHARACTER, SAVED_WINDOW) }

                // A StateFlow, so the dock reads the live list without a collector.
                assertIs<StateFlow<List<String>>>(viewModel.openWindows)
                assertEquals(emptyList(), viewModel.openWindows.value)
                assertFalse(viewModel.isWindowsRestored, "nothing has been restored before the character is known")

                session.client.characterId.value = CHARACTER
                // Restoration completes independently of openWindows; this test never subscribes
                // to it, so only an eagerly started flow can carry the saved window in .value.
                awaitWithin("restoration completed but the accessor still reads false") {
                    viewModel.isWindowsRestored
                }
                awaitWithin("the restored window never reached the eagerly started open-window list") {
                    SAVED_WINDOW in viewModel.openWindows.value
                }
                assertEquals(listOf(SAVED_WINDOW), viewModel.openWindows.value)
            } finally {
                session.close()
            }
        }

    @Test
    fun `the restore flag waits for the saved windows to reach the dock list`() =
        runComposeUiTest {
            val dao =
                GatedWindowSettingsDao(
                    WindowSettingsEntity(characterId = CHARACTER, name = SAVED_WINDOW, open = true),
                )
            val container = testAppContainer(dir, Dispatchers.IO)
            val windowRegistry = container.windowRegistryFactory.create()
            val client = FakeWarlockClient(windowRegistry)
            val repository =
                WindowSettingsRepository(
                    dao,
                    CharacterConfigStore(dir.resolve("gated-config").toString(), SystemFileSystem),
                    SettingsProblems(dir.toString()),
                )
            val viewModel = gatedViewModel(container, client, windowRegistry, repository)
            try {
                assertFalse(viewModel.isWindowsRestored, "nothing has been restored before the character is known")

                client.characterId.value = CHARACTER
                // The restore has asked the repository for the character's rows and is parked there:
                // a flag tied to identification rather than to the loaded list would already be true.
                awaitWithin("the restore never asked for the character's saved windows") {
                    dao.requested.isCompleted
                }
                assertFalse(
                    viewModel.isWindowsRestored,
                    "the saved rows are still withheld, so the layout cannot be restored yet",
                )
                assertTrue(viewModel.windowUiStates.value.isEmpty(), "the withheld rows reach no window")

                dao.release.complete(Unit)
                awaitWithin("the restore never completed after its rows were released") {
                    viewModel.isWindowsRestored
                }
                assertTrue(
                    viewModel.windowUiStates.value.any { it.name == SAVED_WINDOW },
                    "the flag must not report restored before the saved window is in the dock list",
                )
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
        const val SAVED_WINDOW = "room"
    }
}
