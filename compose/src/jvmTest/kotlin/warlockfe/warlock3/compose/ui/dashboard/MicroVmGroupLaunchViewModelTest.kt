package warlockfe.warlock3.compose.ui.dashboard

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import warlockfe.warlock3.compose.AppContainer
import warlockfe.warlock3.compose.LichVmAgent
import warlockfe.warlock3.compose.LichVmCharacter
import warlockfe.warlock3.compose.LichVmClientHandle
import warlockfe.warlock3.compose.LichVmCreateException
import warlockfe.warlock3.compose.LichVmGroupConnectUseCase
import warlockfe.warlock3.compose.LichVmSession
import warlockfe.warlock3.compose.LichVmSessionApi
import warlockfe.warlock3.compose.deleteTestDir
import warlockfe.warlock3.compose.model.GameState
import warlockfe.warlock3.compose.testAppContainer
import warlockfe.warlock3.core.lichvm.LichVmUploadPreparer
import warlockfe.warlock3.core.lichvm.LichVmUploads
import warlockfe.warlock3.core.prefs.LichVmSettings
import warlockfe.warlock3.core.prefs.models.AccountEntity
import warlockfe.warlock3.core.sge.AutoConnectResult
import warlockfe.warlock3.core.sge.ConnectionProxySettings
import warlockfe.warlock3.core.sge.MicroVmGroup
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
import kotlin.test.assertNull
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class MicroVmGroupLaunchViewModelTest {
    private lateinit var dir: java.nio.file.Path

    @BeforeTest
    fun setUp() {
        dir = Files.createTempDirectory("microvm-group-launch-vm-test")
    }

    @AfterTest
    fun tearDown() {
        Dispatchers.resetMain()
        deleteTestDir(dir)
    }

    private class FakeTabs : MultiLaunchTabs {
        val opened = mutableListOf<GameState>()
        val selected = mutableListOf<GameState>()
        val discarded = mutableListOf<GameState>()

        override fun alreadyConnected(): Set<String> = emptySet()

        override fun openTab(): GameState = GameState(startupConnection = null).also { opened += it }

        override fun select(tab: GameState) {
            selected += tab
        }

        override fun discardTab(tab: GameState) {
            discarded += tab
        }
    }

    private fun fakeSgeClientFactory() =
        object : SgeClientFactory {
            override fun create() =
                object : SgeClient {
                    override val eventFlow = MutableSharedFlow<SgeEvent>()

                    override suspend fun connect(settings: SgeSettings) = false

                    override suspend fun login(
                        username: String,
                        password: String,
                    ) {}

                    override suspend fun requestGameList() {}

                    override suspend fun requestCharacterList() {}

                    override suspend fun selectGame(gameCode: String) {}

                    override suspend fun selectCharacter(characterCode: String) {}

                    override suspend fun autoConnect(
                        settings: SgeSettings,
                        connection: StoredConnection,
                    ) = AutoConnectResult.Failure("not used")

                    override fun close() {}
                }
        }

    private fun groupUseCase(
        onCreateSession: () -> Unit = {},
        failCreate: Boolean = false,
    ): LichVmGroupConnectUseCase =
        LichVmGroupConnectUseCase(
            api =
                object : LichVmSessionApi {
                    override suspend fun createSession(settings: LichVmSettings): LichVmSession {
                        onCreateSession()
                        if (failCreate) throw LichVmCreateException(502)
                        return LichVmSession("session-1", "wss://example.invalid/ws", "token") {}
                    }
                },
            settingsProvider = { LichVmSettings(baseUrl = "https://lich.example.com", controlToken = "token") },
            uploadPreparer = LichVmUploadPreparer.NONE,
            authenticate = { _, _, _ ->
                listOf("GAME=STORM", "GAMECODE=GS3", "GAMEHOST=example.invalid", "GAMEPORT=10024", "KEY=key")
            },
            createAgent = {
                object : LichVmAgent {
                    override suspend fun connect(session: LichVmSession) {}

                    override suspend fun start(
                        character: LichVmCharacter,
                        uploads: LichVmUploads,
                    ) {}

                    override suspend fun start(
                        characters: List<LichVmCharacter>,
                        uploads: LichVmUploads,
                    ) {}

                    override suspend fun awaitStarted() {}

                    override suspend fun close() {}

                    override suspend fun abort() {}
                }
            },
            createGames = { _, starters -> starters.map { LichVmClientHandle(Unit) {} } },
        )

    private suspend fun buildVm(
        gameState: GameState,
        container: AppContainer,
        groupUseCase: LichVmGroupConnectUseCase,
    ): DashboardViewModel {
        val sgeSettings = SgeSettings(host = "127.0.0.1", port = 1, certificate = ByteArray(0), secure = false)
        return DashboardViewModel(
            gameState = gameState,
            sgeSettings = sgeSettings,
            connectionRepository = container.connectionRepository,
            connectionSettingsRepository = container.connectionSettingsRepository,
            sgeClientFactory = fakeSgeClientFactory(),
            connectToGame = container.connectToGameUseCase,
            gameStarter = container.gameViewModelFactory.starter(gameState),
            tabStarter = { tab -> container.gameViewModelFactory.starter(tab) },
            clientSettingRepository = container.clientSettings,
            accountRepository = container.accountRepository,
            mudMobileApi = container.mudMobileApi,
            mudMobileConnect = container.mudMobileConnectUseCase,
            mudMobileDiscover = container.mudMobileDiscoverUseCase,
            warlockSettingsSync = container.warlockSettingsSync,
            connectToTelnet = container.connectToTelnetUseCase,
            lichVmConnectUseCase = container.lichVmConnectUseCase,
            lichVmGroupConnectUseCase = groupUseCase,
        )
    }

    private suspend fun seedConnections(container: AppContainer): List<StoredConnection> {
        container.accountRepository.save(AccountEntity(username = "acct", password = "pw"))
        container.connectionRepository.save("acct", "Tholan", "GS3", "Tholan")
        container.connectionRepository.save("acct", "Aelith", "GS3", "Aelith")
        val connections = container.connectionRepository.observeAllConnections().first { it.isNotEmpty() }
        return connections.sortedBy { it.name }
    }

    @Test
    fun `launchMicroVmGroup opens one tab per member and selects the first`() =
        runTest {
            Dispatchers.setMain(StandardTestDispatcher(testScheduler))
            val gameState = GameState()
            val tabs = FakeTabs()
            gameState.multiLaunchTabs = tabs
            val container = testAppContainer(dir, StandardTestDispatcher(testScheduler))
            val connections = seedConnections(container)
            var createCalls = 0
            val viewModel = buildVm(gameState, container, groupUseCase(onCreateSession = { createCalls++ }))
            val group = MicroVmGroup(id = "g1", name = "Hunt", connectionIds = listOf("gs3:tholan", "gs3:aelith"))

            viewModel.launchMicroVmGroup(group, connections)
            advanceUntilIdle()

            assertEquals(1, createCalls)
            assertEquals(2, tabs.opened.size)
            assertEquals(listOf("gs3:tholan", "gs3:aelith"), tabs.opened.map { it.launchedConnectionId })
            assertEquals(listOf(tabs.opened.first()), tabs.selected)
            assertTrue(tabs.discarded.isEmpty())
            assertNull(viewModel.connectError)
            assertFalse(viewModel.busy)
        }

    @Test
    fun `launchMicroVmGroup discards opened tabs when the session fails`() =
        runTest {
            Dispatchers.setMain(StandardTestDispatcher(testScheduler))
            val gameState = GameState()
            val tabs = FakeTabs()
            gameState.multiLaunchTabs = tabs
            val container = testAppContainer(dir, StandardTestDispatcher(testScheduler))
            val connections = seedConnections(container)
            val viewModel = buildVm(gameState, container, groupUseCase(failCreate = true))
            val group = MicroVmGroup(id = "g1", name = "Hunt", connectionIds = listOf("gs3:tholan", "gs3:aelith"))

            viewModel.launchMicroVmGroup(group, connections)
            advanceUntilIdle()

            assertEquals(2, tabs.opened.size)
            assertEquals(tabs.opened, tabs.discarded)
            assertTrue(tabs.selected.isEmpty())
            assertEquals("The Lich MicroVM failed to start. Please try again.", viewModel.connectError)
            assertFalse(viewModel.busy)
        }

    @Test
    fun `launchMicroVmGroup refuses a member without a saved password before opening tabs`() =
        runTest {
            Dispatchers.setMain(StandardTestDispatcher(testScheduler))
            val gameState = GameState()
            val tabs = FakeTabs()
            gameState.multiLaunchTabs = tabs
            val container = testAppContainer(dir, StandardTestDispatcher(testScheduler))
            val connections = seedConnections(container)
            var createCalls = 0
            val viewModel = buildVm(gameState, container, groupUseCase(onCreateSession = { createCalls++ }))
            val noPassword = connections.first().copy(password = null)
            val members = listOf(noPassword, connections.last())
            val group = MicroVmGroup(id = "g1", name = "Hunt", connectionIds = members.map { it.id })

            viewModel.launchMicroVmGroup(group, connections = members)
            advanceUntilIdle()

            assertEquals(0, createCalls)
            assertTrue(tabs.opened.isEmpty())
            assertTrue(viewModel.connectError.orEmpty().contains("No password is saved"))
        }
}
