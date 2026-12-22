package warlockfe.warlock3.compose.ui.dashboard

import io.ktor.client.HttpClient
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import warlockfe.warlock3.compose.AppContainer
import warlockfe.warlock3.compose.GameConnectResult
import warlockfe.warlock3.compose.GameConnection
import warlockfe.warlock3.compose.GameStarter
import warlockfe.warlock3.compose.LichVmAgent
import warlockfe.warlock3.compose.LichVmAgentException
import warlockfe.warlock3.compose.LichVmCharacter
import warlockfe.warlock3.compose.LichVmClientHandle
import warlockfe.warlock3.compose.LichVmConnectUseCase
import warlockfe.warlock3.compose.LichVmLoginException
import warlockfe.warlock3.compose.LichVmSession
import warlockfe.warlock3.compose.LichVmSessionApi
import warlockfe.warlock3.compose.MudMobileConnectUseCase
import warlockfe.warlock3.compose.ReplaySocket
import warlockfe.warlock3.compose.deleteTestDir
import warlockfe.warlock3.compose.model.GameScreen
import warlockfe.warlock3.compose.model.GameState
import warlockfe.warlock3.compose.testAppContainer
import warlockfe.warlock3.core.lichvm.LichVmUploadPreparer
import warlockfe.warlock3.core.lichvm.LichVmUploads
import warlockfe.warlock3.core.mudmobile.MudMobileApi
import warlockfe.warlock3.core.prefs.LichVmSettings
import warlockfe.warlock3.core.sge.AutoConnectResult
import warlockfe.warlock3.core.sge.ConnectionProxySettings
import warlockfe.warlock3.core.sge.SgeClient
import warlockfe.warlock3.core.sge.SgeClientFactory
import warlockfe.warlock3.core.sge.SgeEvent
import warlockfe.warlock3.core.sge.SgeSettings
import warlockfe.warlock3.core.sge.StoredConnection
import java.nio.file.Files
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class LichVmDashboardTest {
    private lateinit var dir: java.nio.file.Path

    @BeforeTest
    fun setUp() {
        dir = Files.createTempDirectory("lichvm-dashboard-test")
    }

    @AfterTest
    fun tearDown() {
        Dispatchers.resetMain()
        deleteTestDir(dir)
    }

    private fun connection() =
        StoredConnection(
            id = "gs3:test",
            name = "Test",
            username = "acct",
            password = "pw",
            character = "TestCharacter",
            code = "GS3",
            proxySettings = ConnectionProxySettings.NONE,
            lichVm = true,
        )

    private class RecordingApi(
        private val onDelete: suspend (String) -> Unit = {},
        private val events: MutableList<String> = mutableListOf(),
    ) : LichVmSessionApi {
        val created = mutableListOf<String>()
        val deleted = mutableListOf<String>()
        val sessionSettings = mutableListOf<LichVmSettings>()
        var counter = 0

        override suspend fun createSession(settings: LichVmSettings): LichVmSession {
            sessionSettings += settings
            val id = "session-${++counter}"
            created += id
            events += "create-$id"
            return LichVmSession(id, "wss://example.invalid/session", "token-$counter") {
                events += "delete-start-$id"
                deleted += id
                onDelete(id)
                events += "delete-end-$id"
            }
        }
    }

    private class RecordingAgent(
        private val onConnect: suspend () -> Unit = {},
        private val onStart: suspend () -> Unit = {},
    ) : LichVmAgent {
        var closed = false
        var character: LichVmCharacter? = null
        var uploads: LichVmUploads? = null

        override suspend fun connect(session: LichVmSession) {
            onConnect()
        }

        override suspend fun start(
            character: LichVmCharacter,
            uploads: LichVmUploads,
        ) {
            this.character = character
            this.uploads = uploads
            onStart()
        }

        override suspend fun awaitStarted() = Unit

        override suspend fun close() {
            closed = true
        }
    }

    private suspend fun dashboard(
        gameState: GameState,
        container: AppContainer,
        lichVm: LichVmConnectUseCase,
        configureLichVm: Boolean = true,
        mudMobileApi: MudMobileApi = container.mudMobileApi,
        mudMobileConnect: MudMobileConnectUseCase = container.mudMobileConnectUseCase,
    ): DashboardViewModel {
        val sgeSettings = SgeSettings(host = "127.0.0.1", port = 1, certificate = ByteArray(0), secure = false)
        if (configureLichVm) {
            container.clientSettings.saveLichVmSettings(
                LichVmSettings(baseUrl = "https://lich.example.com", controlToken = "test-control-token"),
            )
        }
        return DashboardViewModel(
            gameState = gameState,
            sgeSettings = sgeSettings,
            connectionRepository = container.connectionRepository,
            connectionSettingsRepository = container.connectionSettingsRepository,
            sgeClientFactory = container.sgeClientFactory,
            connectToGame = container.connectToGameUseCase,
            gameStarter = container.gameViewModelFactory.starter(gameState),
            tabStarter = { tab -> container.gameViewModelFactory.starter(tab) },
            clientSettingRepository = container.clientSettings,
            accountRepository = container.accountRepository,
            mudMobileApi = mudMobileApi,
            mudMobileConnect = mudMobileConnect,
            mudMobileDiscover = container.mudMobileDiscoverUseCase,
            warlockSettingsSync = container.warlockSettingsSync,
            connectToTelnet = container.connectToTelnetUseCase,
            lichVmConnectUseCase = lichVm,
        )
    }

    private fun useCase(
        api: LichVmSessionApi,
        authenticate: suspend (SgeSettings, StoredConnection, String) -> List<String>,
        createAgent: () -> LichVmAgent,
        createGame: suspend (LichVmAgent, suspend () -> GameConnectResult, GameStarter) -> LichVmClientHandle<Unit>,
        settingsProvider: () -> LichVmSettings = {
            LichVmSettings("https://lich.example.com", "test-control-token")
        },
    ) = LichVmConnectUseCase(
        api = api,
        settingsProvider = settingsProvider,
        uploadPreparer = LichVmUploadPreparer.NONE,
        authenticate = authenticate,
        createAgent = createAgent,
        createGame = createGame,
    )

    private fun TestScope.awaitUntil(
        advanceTime: Boolean = true,
        condition: () -> Boolean,
    ) {
        val deadline = System.currentTimeMillis() + 5_000
        while (!condition() && System.currentTimeMillis() < deadline) {
            if (advanceTime) advanceUntilIdle() else runCurrent()
            Thread.sleep(5)
        }
        if (advanceTime) advanceUntilIdle() else runCurrent()
        assertTrue(condition(), "condition was not met before the deadline")
    }

    @Test
    fun lichVmFailureReturnsToDashboardWithItsError() =
        runTest {
            Dispatchers.setMain(StandardTestDispatcher(testScheduler))
            val container = testAppContainer(dir, StandardTestDispatcher(testScheduler))
            val gameState = GameState(startupConnection = null)
            val api = RecordingApi()
            val lichVm =
                useCase(
                    api = api,
                    authenticate = { _, _, _ -> throw LichVmLoginException("No password saved for acct") },
                    createAgent = { RecordingAgent() },
                    createGame = { _, _, _ -> error("should not create a game") },
                )
            val viewModel = dashboard(gameState, container, lichVm)

            viewModel.connect(connection())
            awaitUntil { !viewModel.busy }

            assertEquals("No password saved for acct", viewModel.connectError)
            assertEquals(GameScreen.Dashboard, gameState.screen)
            assertTrue(api.created.isEmpty())
            assertTrue(api.deleted.isEmpty())
        }

    @Test
    fun lichVmSuccessOpensConnectedGame() =
        runTest {
            Dispatchers.setMain(StandardTestDispatcher(testScheduler))
            val container = testAppContainer(dir, StandardTestDispatcher(testScheduler))
            val gameState = GameState(startupConnection = null)
            val api = RecordingApi()
            val lichVm =
                useCase(
                    api = api,
                    authenticate = { _, _, _ -> listOf("GAME=GS3", "KEY=fake-key") },
                    createAgent = { RecordingAgent() },
                    createGame = { _, reconnect, starter ->
                        val registry = container.windowRegistryFactory.create()
                        val client =
                            container.warlockClientFactory.createClient(
                                windowRegistry = registry,
                                socket = ReplaySocket(emptyList()),
                            )
                        starter.start(
                            GameConnection(
                                client = client,
                                windowRegistry = registry,
                                key = "",
                                reconnect = reconnect,
                                remote = true,
                            ),
                        )
                        LichVmClientHandle(Unit) {}
                    },
                )
            val viewModel = dashboard(gameState, container, lichVm)

            viewModel.connect(connection())
            awaitUntil { gameState.screen is GameScreen.ConnectedGameState && !viewModel.busy }

            val game = assertIs<GameScreen.ConnectedGameState>(gameState.screen).viewModel
            assertNull(viewModel.connectError)
            assertEquals(listOf("session-1"), api.created)
            assertTrue(api.deleted.isEmpty())

            // Cancelling after the handoff must leave the established session alone.
            viewModel.cancelConnect()
            advanceUntilIdle()
            assertTrue(api.deleted.isEmpty())
            assertEquals(GameScreen.ConnectedGameState::class, gameState.screen::class)

            game.close()
            advanceUntilIdle()
        }

    @Test
    fun lichVmStatusesUpdateDashboardInOrder() =
        runTest {
            Dispatchers.setMain(StandardTestDispatcher(testScheduler))
            val container = testAppContainer(dir, StandardTestDispatcher(testScheduler))
            val gameState = GameState(startupConnection = null)
            val api = RecordingApi()
            val observed = mutableListOf<String?>()
            lateinit var viewModel: DashboardViewModel
            val lichVm =
                useCase(
                    api =
                        object : LichVmSessionApi by api {
                            override suspend fun createSession(settings: LichVmSettings): LichVmSession {
                                observed += viewModel.message
                                return api.createSession(settings)
                            }
                        },
                    authenticate = { _, _, _ ->
                        observed += viewModel.message
                        listOf("GAME=GS3", "KEY=fake-key")
                    },
                    createAgent = {
                        RecordingAgent(
                            onConnect = { observed += viewModel.message },
                        )
                    },
                    createGame = { _, _, _ -> LichVmClientHandle(Unit) {} },
                )
            viewModel = dashboard(gameState, container, lichVm)

            viewModel.connect(connection())
            awaitUntil { !viewModel.busy }

            assertEquals(
                listOf<String?>(
                    "Logging in to SGE...",
                    "Starting cloud session... (can take 10–30 s)",
                    "Connecting to the game...",
                ),
                observed,
            )
        }

    @Test
    fun cancelLichVmConnectCleansUpAndDoesNotShowError() =
        runTest {
            Dispatchers.setMain(StandardTestDispatcher(testScheduler))
            val container = testAppContainer(dir, StandardTestDispatcher(testScheduler))
            val gameState = GameState(startupConnection = null)
            val api = RecordingApi()
            val entered = CompletableDeferred<Unit>()
            val agent =
                RecordingAgent(
                    onConnect = {
                        entered.complete(Unit)
                        awaitCancellation()
                    },
                )
            val lichVm =
                useCase(
                    api = api,
                    authenticate = { _, _, _ -> listOf("GAME=GS3", "KEY=fake-key") },
                    createAgent = { agent },
                    createGame = { _, _, _ -> error("should not create a game") },
                )
            val viewModel = dashboard(gameState, container, lichVm)

            viewModel.connect(connection())
            awaitUntil { entered.isCompleted }
            viewModel.cancelConnect()
            awaitUntil { !viewModel.busy }

            assertNull(viewModel.connectError)
            assertEquals(listOf("session-1"), api.deleted)
            assertTrue(agent.closed)
            assertEquals(GameScreen.Dashboard, gameState.screen)
        }

    @Test
    fun repeatedLichVmConnectAfterSessionCreationDoesNotProvisionAgain() =
        runTest {
            Dispatchers.setMain(StandardTestDispatcher(testScheduler))
            val container = testAppContainer(dir, StandardTestDispatcher(testScheduler))
            val gameState = GameState(startupConnection = null)
            val api = RecordingApi()
            val firstEntered = CompletableDeferred<Unit>()
            val agent =
                RecordingAgent(
                    onConnect = {
                        firstEntered.complete(Unit)
                        awaitCancellation()
                    },
                )
            val lichVm =
                useCase(
                    api = api,
                    authenticate = { _, _, _ -> listOf("GAME=GS3", "KEY=fake-key") },
                    createAgent = { agent },
                    createGame = { _, _, _ -> error("should not create a game") },
                )
            val viewModel = dashboard(gameState, container, lichVm)

            viewModel.connect(connection())
            awaitUntil(advanceTime = false) { firstEntered.isCompleted }
            assertEquals(listOf("session-1"), api.created)

            viewModel.connect(connection())
            runCurrent()

            assertTrue(viewModel.busy)
            assertEquals(listOf("session-1"), api.created)
            assertTrue(api.deleted.isEmpty())
            assertFalse(agent.closed)

            viewModel.cancelConnect()
            awaitUntil { !viewModel.busy }

            assertEquals(listOf("session-1"), api.created)
            assertEquals(listOf("session-1"), api.deleted)
            assertTrue(agent.closed)
            assertNull(viewModel.connectError)
            assertEquals(GameScreen.Dashboard, gameState.screen)
        }

    @Test
    fun settingsChangedWhileSgeLoginIsPausedStillUseTheValidatedSnapshot() =
        runTest {
            Dispatchers.setMain(StandardTestDispatcher(testScheduler))
            val container = testAppContainer(dir, StandardTestDispatcher(testScheduler))
            val gameState = GameState(startupConnection = null)
            val loginStarted = CompletableDeferred<Unit>()
            val releaseLogin = CompletableDeferred<Unit>()
            val api = RecordingApi()
            val lichVm =
                useCase(
                    api = api,
                    authenticate = { _, _, _ ->
                        loginStarted.complete(Unit)
                        releaseLogin.await()
                        listOf("GAME=GS3", "KEY=fake-key")
                    },
                    createAgent = { RecordingAgent() },
                    createGame = { _, _, _ -> LichVmClientHandle(Unit) {} },
                )
            val viewModel = dashboard(gameState, container, lichVm)

            viewModel.connect(connection())
            awaitUntil(advanceTime = false) { loginStarted.isCompleted }
            container.clientSettings
                .saveLichVmSettings(
                    LichVmSettings(
                        baseUrl = "https://other.example.com",
                        controlToken = "other-control-token",
                    ),
                ).getOrThrow()
            releaseLogin.complete(Unit)
            awaitUntil { !viewModel.busy }

            assertEquals(
                listOf(
                    LichVmSettings(
                        baseUrl = "https://lich.example.com",
                        controlToken = "test-control-token",
                    ),
                ),
                api.sessionSettings,
            )
            assertNull(viewModel.connectError)
            assertEquals(GameScreen.Dashboard, gameState.screen)
        }

    @Test
    fun cancelWhileDeleteIsPendingAfterFailureDoesNotShowError() =
        runTest {
            Dispatchers.setMain(StandardTestDispatcher(testScheduler))
            val container = testAppContainer(dir, StandardTestDispatcher(testScheduler))
            val gameState = GameState(startupConnection = null)
            val deleting = CompletableDeferred<Unit>()
            val releaseDelete = CompletableDeferred<Unit>()
            val api =
                RecordingApi(
                    onDelete = {
                        deleting.complete(Unit)
                        releaseDelete.await()
                    },
                )
            val lichVm =
                useCase(
                    api = api,
                    authenticate = { _, _, _ -> listOf("GAME=GS3", "KEY=fake-key") },
                    createAgent = {
                        RecordingAgent(
                            onStart = { throw LichVmAgentException() },
                        )
                    },
                    createGame = { _, _, _ -> error("should not create a game") },
                )
            val viewModel = dashboard(gameState, container, lichVm)

            viewModel.connect(connection())
            awaitUntil(advanceTime = false) { deleting.isCompleted }
            viewModel.cancelConnect()
            releaseDelete.complete(Unit)
            awaitUntil { !viewModel.busy }

            assertNull(viewModel.connectError)
            assertEquals(listOf("session-1"), api.deleted)
            assertEquals(GameScreen.Dashboard, gameState.screen)
        }

    @Test
    fun connectWhileCleanupIsPendingDoesNotProvisionAnotherSession() =
        runTest {
            Dispatchers.setMain(StandardTestDispatcher(testScheduler))
            val container = testAppContainer(dir, StandardTestDispatcher(testScheduler))
            val gameState = GameState(startupConnection = null)
            val events = mutableListOf<String>()
            val firstEntered = CompletableDeferred<Unit>()
            val deleting = CompletableDeferred<Unit>()
            val releaseDelete = CompletableDeferred<Unit>()
            val api =
                RecordingApi(
                    events = events,
                    onDelete = {
                        deleting.complete(Unit)
                        releaseDelete.await()
                    },
                )
            val lichVm =
                useCase(
                    api = api,
                    authenticate = { _, _, _ -> listOf("GAME=GS3", "KEY=fake-key") },
                    createAgent = {
                        RecordingAgent(
                            onConnect = {
                                firstEntered.complete(Unit)
                                awaitCancellation()
                            },
                        )
                    },
                    createGame = { _, _, _ -> error("should not create a game") },
                )
            val viewModel = dashboard(gameState, container, lichVm)

            viewModel.connect(connection())
            awaitUntil(advanceTime = false) { firstEntered.isCompleted }
            viewModel.cancelConnect()
            awaitUntil(advanceTime = false) { deleting.isCompleted }

            viewModel.connect(connection())
            runCurrent()

            assertTrue(viewModel.busy)
            assertEquals(listOf("session-1"), api.created)

            releaseDelete.complete(Unit)
            awaitUntil { !viewModel.busy }

            assertEquals(listOf("session-1"), api.created)
            assertEquals(listOf("session-1"), api.deleted)
            assertEquals(
                listOf("create-session-1", "delete-start-session-1", "delete-end-session-1"),
                events,
            )
            assertNull(viewModel.connectError)
            assertEquals(GameScreen.Dashboard, gameState.screen)
        }

    @Test
    fun unconfiguredLichVmDoesNotProvision() =
        runTest {
            Dispatchers.setMain(StandardTestDispatcher(testScheduler))
            val container = testAppContainer(dir, StandardTestDispatcher(testScheduler))
            val gameState = GameState(startupConnection = null)
            val api = RecordingApi()
            var logins = 0
            val lichVm =
                useCase(
                    api = api,
                    authenticate = { _, _, _ ->
                        logins++
                        listOf("GAME=GS3", "KEY=fake-key")
                    },
                    createAgent = { RecordingAgent() },
                    createGame = { _, _, _ -> error("should not create a game") },
                )
            val viewModel = dashboard(gameState, container, lichVm, configureLichVm = false)

            viewModel.connect(connection())
            awaitUntil { viewModel.connectError != null }

            assertTrue(assertNotNull(viewModel.connectError).contains("Settings"))
            assertEquals(0, logins)
            assertTrue(api.created.isEmpty())
            assertFalse(viewModel.busy)
            assertEquals(GameScreen.Dashboard, gameState.screen)
        }

    @Test
    fun malformedControlPlaneUrlDoesNotProvision() =
        runTest {
            Dispatchers.setMain(StandardTestDispatcher(testScheduler))
            val container = testAppContainer(dir, StandardTestDispatcher(testScheduler))
            val gameState = GameState(startupConnection = null)
            val api = RecordingApi()
            var logins = 0
            val lichVm =
                useCase(
                    api = api,
                    authenticate = { _, _, _ ->
                        logins++
                        listOf("GAME=GS3", "KEY=fake-key")
                    },
                    createAgent = { RecordingAgent() },
                    createGame = { _, _, _ -> error("should not create a game") },
                )
            val viewModel = dashboard(gameState, container, lichVm)
            container.clientSettings.putLichVmBaseUrl("not-a-url")

            viewModel.connect(connection())
            awaitUntil { viewModel.connectError != null }

            assertNotNull(viewModel.connectError)
            assertEquals(0, logins)
            assertTrue(api.created.isEmpty())
            assertFalse(viewModel.busy)
        }

    @Test
    fun conflictingConnectionModesDoNotProvision() =
        runTest {
            Dispatchers.setMain(StandardTestDispatcher(testScheduler))
            val container = testAppContainer(dir, StandardTestDispatcher(testScheduler))
            val gameState = GameState(startupConnection = null)
            val api = RecordingApi()
            val lichVm =
                useCase(
                    api = api,
                    authenticate = { _, _, _ -> listOf("GAME=GS3", "KEY=fake-key") },
                    createAgent = { RecordingAgent() },
                    createGame = { _, _, _ -> error("should not create a game") },
                )
            val viewModel = dashboard(gameState, container, lichVm)

            viewModel.connect(connection().copy(mudMobile = true))
            awaitUntil { viewModel.connectError != null }
            assertNotNull(viewModel.connectError)
            assertTrue(api.created.isEmpty())
            assertFalse(viewModel.busy)

            viewModel.dismissConnectError()
            viewModel.connect(
                connection().copy(
                    proxySettings = ConnectionProxySettings(enabled = true, launchCommand = "lich", host = null, port = null),
                ),
            )
            awaitUntil { viewModel.connectError != null }
            assertNotNull(viewModel.connectError)
            assertTrue(api.created.isEmpty())
            assertFalse(viewModel.busy)
            assertEquals(GameScreen.Dashboard, gameState.screen)
        }

    @Test
    fun rapidConnectProvisionsOnlyOnce() =
        runTest {
            Dispatchers.setMain(StandardTestDispatcher(testScheduler))
            val container = testAppContainer(dir, StandardTestDispatcher(testScheduler))
            val gameState = GameState(startupConnection = null)
            val api = RecordingApi()
            val lichVm =
                useCase(
                    api = api,
                    authenticate = { _, _, _ -> listOf("GAME=GS3", "KEY=fake-key") },
                    createAgent = { RecordingAgent() },
                    createGame = { _, _, _ -> LichVmClientHandle(Unit) {} },
                )
            val viewModel = dashboard(gameState, container, lichVm)

            viewModel.connect(connection())
            viewModel.connect(connection())
            awaitUntil { !viewModel.busy }

            assertEquals(1, api.created.size)
            assertNull(viewModel.connectError)
        }

    @Test
    fun passwordConfirmationWithConflictingModesProvisionsNothing() =
        runTest {
            Dispatchers.setMain(StandardTestDispatcher(testScheduler))
            val container = testAppContainer(dir, StandardTestDispatcher(testScheduler))
            val gameState = GameState(startupConnection = null)
            val api = RecordingApi()
            var logins = 0
            val lichVm =
                useCase(
                    api = api,
                    authenticate = { _, _, _ ->
                        logins++
                        listOf("GAME=GS3", "KEY=fake-key")
                    },
                    createAgent = { RecordingAgent() },
                    createGame = { _, _, _ -> error("should not create a game") },
                )
            val viewModel = dashboard(gameState, container, lichVm)
            // Drain the dashboard's startup work before connecting the MUD Mobile account, so its
            // init observer does not start a real character refresh against the network.
            runCurrent()
            container.clientSettings.putMudMobileToken("mud-mobile-token")

            viewModel.updatePasswordAndConnect(
                connection().copy(mudMobile = true, password = ""),
                "pw",
            )
            runCurrent()

            assertFalse(viewModel.mudMobileConnecting)
            awaitUntil { viewModel.connectError != null }
            assertNotNull(viewModel.connectError)
            assertFalse(viewModel.mudMobileConnecting)
            assertEquals(0, logins)
            assertTrue(api.created.isEmpty())
            assertFalse(viewModel.busy)
            assertEquals(GameScreen.Dashboard, gameState.screen)
        }

    @Test
    fun reconnectReadsChangedAndClearedSettings() =
        runTest {
            Dispatchers.setMain(StandardTestDispatcher(testScheduler))
            val container = testAppContainer(dir, StandardTestDispatcher(testScheduler))
            val gameState = GameState(startupConnection = null)
            val api = RecordingApi()
            val reconnects = mutableListOf<suspend () -> GameConnectResult>()
            val lichVm =
                useCase(
                    api = api,
                    authenticate = { _, _, _ -> listOf("GAME=GS3", "KEY=fake-key") },
                    createAgent = { RecordingAgent() },
                    createGame = { _, reconnect, _ ->
                        reconnects += reconnect
                        LichVmClientHandle(Unit) {}
                    },
                    settingsProvider = { container.clientSettings.getLichVmSettings() },
                )
            val viewModel = dashboard(gameState, container, lichVm)

            viewModel.connect(connection())
            awaitUntil { !viewModel.busy }
            assertEquals(
                listOf(LichVmSettings("https://lich.example.com", "test-control-token")),
                api.sessionSettings,
            )

            container.clientSettings
                .saveLichVmSettings(LichVmSettings("https://other.example.com", "other-control-token"))
                .getOrThrow()
            assertEquals(GameConnectResult.Started, reconnects.single().invoke())
            assertEquals(
                LichVmSettings("https://other.example.com", "other-control-token"),
                api.sessionSettings.last(),
            )

            container.clientSettings
                .saveLichVmSettings(LichVmSettings(baseUrl = "", controlToken = "other-control-token"))
                .getOrThrow()
            assertIs<GameConnectResult.Failure>(reconnects.last().invoke())
            assertEquals(2, api.sessionSettings.size)
        }

    @Test
    fun cancelBeforeConnectStartsLeavesNoBusyState() =
        runTest {
            Dispatchers.setMain(StandardTestDispatcher(testScheduler))
            val container = testAppContainer(dir, StandardTestDispatcher(testScheduler))
            val gameState = GameState(startupConnection = null)
            val api = RecordingApi()
            val lichVm =
                useCase(
                    api = api,
                    authenticate = { _, _, _ -> listOf("GAME=GS3", "KEY=fake-key") },
                    createAgent = { RecordingAgent() },
                    createGame = { _, _, _ -> error("should not create a game") },
                )
            val viewModel = dashboard(gameState, container, lichVm)

            viewModel.connect(connection())
            viewModel.cancelConnect()
            advanceUntilIdle()

            assertFalse(viewModel.busy)
            assertNull(viewModel.message)
            assertNull(viewModel.connectError)
            assertTrue(api.created.isEmpty())
            assertEquals(GameScreen.Dashboard, gameState.screen)
        }

    @Test
    fun hostlessControlPlaneUrlWithPortDoesNotProvision() =
        runTest {
            Dispatchers.setMain(StandardTestDispatcher(testScheduler))
            val container = testAppContainer(dir, StandardTestDispatcher(testScheduler))
            val gameState = GameState(startupConnection = null)
            val api = RecordingApi()
            var logins = 0
            val lichVm =
                useCase(
                    api = api,
                    authenticate = { _, _, _ ->
                        logins++
                        listOf("GAME=GS3", "KEY=fake-key")
                    },
                    createAgent = { RecordingAgent() },
                    createGame = { _, _, _ -> error("should not create a game") },
                )
            val viewModel = dashboard(gameState, container, lichVm)
            container.clientSettings.putLichVmBaseUrl("http://:8080")

            viewModel.connect(connection())
            awaitUntil { viewModel.connectError != null }

            assertNotNull(viewModel.connectError)
            assertEquals(0, logins)
            assertTrue(api.created.isEmpty())
            assertFalse(viewModel.busy)
        }

    private fun mudMobileHarness(
        container: AppContainer,
        dispatcher: kotlinx.coroutines.CoroutineDispatcher,
        onAutoConnect: suspend () -> AutoConnectResult,
    ): Triple<HttpClient, MudMobileApi, MudMobileConnectUseCase> {
        val httpClient = HttpClient()
        val mudMobileApi = MudMobileApi(httpClient, baseUrl = "http://127.0.0.1:1")
        val mudMobileConnect =
            MudMobileConnectUseCase(
                api = mudMobileApi,
                httpClient = httpClient,
                sgeClientFactory =
                    object : SgeClientFactory {
                        override fun create(): SgeClient =
                            object : SgeClient {
                                override val eventFlow: SharedFlow<SgeEvent> = MutableSharedFlow()

                                override suspend fun connect(settings: SgeSettings): Boolean = true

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
                                ): AutoConnectResult = onAutoConnect()

                                override fun close() = Unit
                            }
                    },
                warlockClientFactory = container.warlockClientFactory,
                windowRegistryFactory = container.windowRegistryFactory,
                ioDispatcher = dispatcher,
            )
        return Triple(httpClient, mudMobileApi, mudMobileConnect)
    }

    @Test
    fun microVmDoesNotStartWhileMudMobileIsConnectingAndCancelStillReachesMudMobile() =
        runTest {
            Dispatchers.setMain(StandardTestDispatcher(testScheduler))
            val dispatcher = StandardTestDispatcher(testScheduler)
            val container = testAppContainer(dir, dispatcher)
            val gameState = GameState(startupConnection = null)
            val api = RecordingApi()
            var lichVmLogins = 0
            val lichVm =
                useCase(
                    api = api,
                    authenticate = { _, _, _ ->
                        lichVmLogins++
                        listOf("GAME=GS3", "KEY=fake-key")
                    },
                    createAgent = { RecordingAgent() },
                    createGame = { _, _, _ -> error("should not create a game") },
                )
            val mudMobileEntered = CompletableDeferred<Unit>()
            var mudMobileCancelled = false
            val (mockHttpClient, mudMobileApi, mudMobileConnect) =
                mudMobileHarness(container, dispatcher) {
                    mudMobileEntered.complete(Unit)
                    try {
                        awaitCancellation()
                    } catch (e: CancellationException) {
                        mudMobileCancelled = true
                        throw e
                    }
                }
            try {
                val viewModel =
                    dashboard(
                        gameState = gameState,
                        container = container,
                        lichVm = lichVm,
                        mudMobileApi = mudMobileApi,
                        mudMobileConnect = mudMobileConnect,
                    )
                runCurrent()
                container.clientSettings.putMudMobileToken("mud-mobile-token")

                val mudMobileConnection =
                    StoredConnection(
                        id = "mm:test",
                        name = "MUD Mobile Test",
                        username = "acct",
                        password = "pw",
                        character = "TestCharacter",
                        code = "GS3",
                        proxySettings = ConnectionProxySettings.NONE,
                        mudMobile = true,
                    )

                viewModel.connect(mudMobileConnection)
                awaitUntil(advanceTime = false) { mudMobileEntered.isCompleted }
                assertTrue(viewModel.mudMobileConnecting)

                // Attempting MicroVM while MUD Mobile is connecting must be ignored without
                // starting MicroVM or breaking MUD Mobile cancellation.
                viewModel.connect(connection())
                runCurrent()

                assertFalse(viewModel.busy)
                assertTrue(viewModel.mudMobileConnecting)
                assertEquals(0, lichVmLogins)
                assertTrue(api.created.isEmpty())
                assertNull(viewModel.connectError)

                viewModel.cancelMudMobileConnect()
                awaitUntil { !viewModel.mudMobileConnecting }

                assertTrue(mudMobileCancelled)
                assertFalse(viewModel.busy)
                assertNull(viewModel.connectError)
            } finally {
                mockHttpClient.close()
            }
        }

    @Test
    fun mudMobileDoesNotStartWhileMicroVmIsConnectingAndCancelStillReachesMicroVm() =
        runTest {
            Dispatchers.setMain(StandardTestDispatcher(testScheduler))
            val dispatcher = StandardTestDispatcher(testScheduler)
            val container = testAppContainer(dir, dispatcher)
            val gameState = GameState(startupConnection = null)
            val api = RecordingApi()
            val agentEntered = CompletableDeferred<Unit>()
            val agent =
                RecordingAgent(
                    onConnect = {
                        agentEntered.complete(Unit)
                        awaitCancellation()
                    },
                )
            val lichVm =
                useCase(
                    api = api,
                    authenticate = { _, _, _ -> listOf("GAME=GS3", "KEY=fake-key") },
                    createAgent = { agent },
                    createGame = { _, _, _ -> error("should not create a game") },
                )
            var mudMobileSgeCalls = 0
            val (mockHttpClient, mudMobileApi, mudMobileConnect) =
                mudMobileHarness(container, dispatcher) {
                    mudMobileSgeCalls++
                    AutoConnectResult.Failure("should not run")
                }
            try {
                val viewModel =
                    dashboard(
                        gameState = gameState,
                        container = container,
                        lichVm = lichVm,
                        mudMobileApi = mudMobileApi,
                        mudMobileConnect = mudMobileConnect,
                    )
                runCurrent()
                container.clientSettings.putMudMobileToken("mud-mobile-token")

                viewModel.connect(connection())
                awaitUntil(advanceTime = false) { agentEntered.isCompleted }
                assertTrue(viewModel.busy)
                assertEquals(listOf("session-1"), api.created)

                val mudMobileConnection =
                    StoredConnection(
                        id = "mm:test",
                        name = "MUD Mobile Test",
                        username = "acct",
                        password = "pw",
                        character = "TestCharacter",
                        code = "GS3",
                        proxySettings = ConnectionProxySettings.NONE,
                        mudMobile = true,
                    )

                // Neither connect() nor direct connectMudMobile() may start or cancel MicroVM.
                viewModel.connect(mudMobileConnection)
                viewModel.connectMudMobile(mudMobileConnection, "pw")
                runCurrent()

                assertFalse(viewModel.mudMobileConnecting)
                assertEquals(0, mudMobileSgeCalls)
                assertTrue(viewModel.busy)
                assertTrue(api.deleted.isEmpty())
                assertFalse(agent.closed)

                viewModel.cancelConnect()
                awaitUntil { !viewModel.busy }

                assertEquals(listOf("session-1"), api.deleted)
                assertTrue(agent.closed)
                assertNull(viewModel.connectError)
                assertEquals(GameScreen.Dashboard, gameState.screen)
            } finally {
                mockHttpClient.close()
            }
        }
}
