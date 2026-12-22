package warlockfe.warlock3.compose.ui.dashboard

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import warlockfe.warlock3.compose.AppContainer
import warlockfe.warlock3.compose.MainScreenViewModels
import warlockfe.warlock3.compose.deleteTestDir
import warlockfe.warlock3.compose.model.GameScreen
import warlockfe.warlock3.compose.model.GameState
import warlockfe.warlock3.compose.testAppContainer
import warlockfe.warlock3.core.sge.AutoConnectResult
import warlockfe.warlock3.core.sge.ConnectionProxySettings
import warlockfe.warlock3.core.sge.SgeClient
import warlockfe.warlock3.core.sge.SgeClientFactory
import warlockfe.warlock3.core.sge.SgeEvent
import warlockfe.warlock3.core.sge.SgeSettings
import warlockfe.warlock3.core.sge.SimuGameCredentials
import warlockfe.warlock3.core.sge.StoredConnection
import java.nio.file.Files
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

private fun conn(id: String) =
    StoredConnection(
        id = id,
        name = id.uppercase(),
        username = "acct",
        password = "pw",
        character = "char-$id",
        code = "C",
        proxySettings = ConnectionProxySettings.NONE,
    )

@OptIn(ExperimentalCoroutinesApi::class)
class MultiLaunchViewModelTest {
    private lateinit var dir: java.nio.file.Path

    @BeforeTest
    fun setUp() {
        dir = Files.createTempDirectory("multi-launch-vm-test")
    }

    @AfterTest
    fun tearDown() {
        Dispatchers.resetMain()
        deleteTestDir(dir)
    }

    private suspend fun dashboard(
        gameState: GameState,
        ioDispatcher: CoroutineDispatcher,
    ): Pair<AppContainer, DashboardViewModel> {
        val appContainer = testAppContainer(dir, ioDispatcher)
        val sgeSettings = SgeSettings(host = "127.0.0.1", port = 1, certificate = ByteArray(0), secure = false)
        return appContainer to MainScreenViewModels(appContainer, sgeSettings).dashboard(gameState)
    }

    private fun fakeSgeClientFactory(
        result: AutoConnectResult,
        closeCalls: MutableList<Boolean> = mutableListOf(),
    ) = object : SgeClientFactory {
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
                ) = result

                override fun close() {
                    closeCalls += true
                }
            }
    }

    private suspend fun directDashboard(
        gameState: GameState,
        ioDispatcher: CoroutineDispatcher,
        tabStarterCalls: MutableList<GameState> = mutableListOf(),
        autoConnectResult: AutoConnectResult = AutoConnectResult.Failure("no such account"),
        closeCalls: MutableList<Boolean> = mutableListOf(),
    ): Pair<AppContainer, DashboardViewModel> {
        val appContainer = testAppContainer(dir, ioDispatcher)
        val sgeSettings = SgeSettings(host = "127.0.0.1", port = 1, certificate = ByteArray(0), secure = false)
        val container = appContainer
        val viewModel =
            DashboardViewModel(
                gameState = gameState,
                sgeSettings = sgeSettings,
                connectionRepository = container.connectionRepository,
                connectionSettingsRepository = container.connectionSettingsRepository,
                sgeClientFactory = fakeSgeClientFactory(autoConnectResult, closeCalls),
                connectToGame = container.connectToGameUseCase,
                gameStarter = container.gameViewModelFactory.starter(gameState),
                tabStarter = { tab ->
                    tabStarterCalls += tab
                    container.gameViewModelFactory.starter(tab)
                },
                clientSettingRepository = container.clientSettings,
                accountRepository = container.accountRepository,
                mudMobileApi = container.mudMobileApi,
                mudMobileConnect = container.mudMobileConnectUseCase,
                mudMobileDiscover = container.mudMobileDiscoverUseCase,
                warlockSettingsSync = container.warlockSettingsSync,
                connectToTelnet = container.connectToTelnetUseCase,
                lichVmConnectUseCase = container.lichVmConnectUseCase,
            )
        return appContainer to viewModel
    }

    private fun awaitConnect(viewModel: DashboardViewModel) {
        // The connect block writes the last-connection id through Room, whose DAO work runs on a
        // real thread; wait for that to finish before the assertions read the tab.
        val deadline = System.currentTimeMillis() + 5_000
        while (viewModel.busy && System.currentTimeMillis() < deadline) {
            Thread.sleep(10)
        }
    }

    @Test
    fun `the batch dials each launch in order and reports them all launched`() =
        runTest {
            Dispatchers.setMain(StandardTestDispatcher(testScheduler))
            val a = conn("a")
            val b = conn("b")
            val calls = mutableListOf<String>()
            val (_, viewModel) = dashboard(GameState(), StandardTestDispatcher(testScheduler))
            viewModel.launchPlan(MultiLaunchPlan(listOf(a, b), emptyList())) { connection ->
                calls += connection.id
                LaunchOutcome.Connected
            }
            advanceUntilIdle()

            assertEquals(listOf("a", "b"), calls)
            assertNotNull(viewModel.connectError)
            assertTrue(viewModel.connectError!!.contains("Launched: A, B"))
            assertFalse(viewModel.connectError!!.contains("Failed:"))
        }

    @Test
    fun `a failed launch is reported and the next one still dials`() =
        runTest {
            Dispatchers.setMain(StandardTestDispatcher(testScheduler))
            val a = conn("a")
            val b = conn("b")
            val c = conn("c")
            val calls = mutableListOf<String>()
            val (_, viewModel) = dashboard(GameState(), StandardTestDispatcher(testScheduler))
            viewModel.launchPlan(MultiLaunchPlan(listOf(a, b, c), emptyList())) { connection ->
                calls += connection.id
                if (connection.id == "b") LaunchOutcome.Failed("wrong password") else LaunchOutcome.Connected
            }
            advanceUntilIdle()

            assertTrue("c" in calls)
            assertNotNull(viewModel.connectError)
            assertTrue(viewModel.connectError!!.contains("Failed: B (wrong password)"))
            val launched = viewModel.connectError!!.lines().single { it.startsWith("Launched: ") }
            assertEquals(setOf("A", "C"), launched.removePrefix("Launched: ").split(", ").toSet())
        }

    @Test
    fun `both dials can be in flight at once`() =
        runTest {
            Dispatchers.setMain(StandardTestDispatcher(testScheduler))
            val a = conn("a")
            val b = conn("b")
            val gate = CompletableDeferred<Unit>()
            var inFlight = 0
            var maxInFlight = 0
            val (_, viewModel) = dashboard(GameState(), StandardTestDispatcher(testScheduler))
            viewModel.launchPlan(MultiLaunchPlan(listOf(a, b), emptyList())) {
                inFlight++
                if (inFlight > maxInFlight) maxInFlight = inFlight
                try {
                    gate.await()
                    LaunchOutcome.Connected
                } finally {
                    inFlight--
                }
            }
            advanceTimeBy(MULTI_LAUNCH_GAP_MS)
            runCurrent()

            assertEquals(2, inFlight)
            assertEquals(2, maxInFlight)

            gate.complete(Unit)
            advanceUntilIdle()
        }

    @Test
    fun `cancelling the batch stops the rest and keeps the launched tabs`() =
        runTest {
            Dispatchers.setMain(StandardTestDispatcher(testScheduler))
            val a = conn("a")
            val b = conn("b")
            val c = conn("c")
            val calls = mutableListOf<String>()
            val never = CompletableDeferred<LaunchOutcome>()
            val (_, viewModel) = dashboard(GameState(), StandardTestDispatcher(testScheduler))
            viewModel.launchPlan(MultiLaunchPlan(listOf(a, b, c), emptyList())) { connection ->
                calls += connection.id
                if (connection.id == "a") LaunchOutcome.Connected else never.await()
            }
            advanceTimeBy(MULTI_LAUNCH_GAP_MS)
            runCurrent()
            viewModel.cancelConnect()
            advanceUntilIdle()

            assertEquals(listOf("a", "b"), calls)
            assertNotNull(viewModel.connectError)
            assertTrue(viewModel.connectError!!.contains("Launch cancelled."))
            assertTrue(viewModel.connectError!!.contains("Launched: A"))
            assertFalse("c" in calls)
            assertFalse(viewModel.busy)
        }

    @Test
    fun `a plan with only skipped connections reports them and dials nothing`() =
        runTest {
            Dispatchers.setMain(StandardTestDispatcher(testScheduler))
            val b = conn("b")
            val calls = mutableListOf<String>()
            val (_, viewModel) = dashboard(GameState(), StandardTestDispatcher(testScheduler))
            viewModel.launchPlan(
                MultiLaunchPlan(emptyList(), listOf(SkippedLaunch(b, MultiLaunchSkip.ALREADY_CONNECTED))),
            ) { connection ->
                calls += connection.id
                LaunchOutcome.Connected
            }
            advanceUntilIdle()

            assertTrue(calls.isEmpty())
            assertEquals("Skipped: B (already connected)", viewModel.connectError)
        }

    @Test
    fun `a single launch has no gap wait`() =
        runTest {
            Dispatchers.setMain(StandardTestDispatcher(testScheduler))
            val a = conn("a")
            val calls = mutableListOf<String>()
            val (_, viewModel) = dashboard(GameState(), StandardTestDispatcher(testScheduler))
            viewModel.launchPlan(MultiLaunchPlan(listOf(a), emptyList())) { connection ->
                calls += connection.id
                LaunchOutcome.Connected
            }
            runCurrent()

            assertEquals(listOf("a"), calls)
        }

    @Test
    fun `a connect records the connection id on its tab`() =
        runTest {
            Dispatchers.setMain(StandardTestDispatcher(testScheduler))
            val a = conn("a")
            val gameState = GameState()
            val (appContainer, viewModel) = directDashboard(gameState, StandardTestDispatcher(testScheduler))
            viewModel.connect(a)
            advanceUntilIdle()
            awaitConnect(viewModel)
            advanceUntilIdle()
            assertEquals("a", gameState.launchedConnectionId)
        }

    @Test
    fun `a failed login shows its reason as the connect error`() =
        runTest {
            Dispatchers.setMain(StandardTestDispatcher(testScheduler))
            val a = conn("a")
            val gameState = GameState()
            val (_, viewModel) = directDashboard(gameState, StandardTestDispatcher(testScheduler))
            viewModel.connect(a)
            advanceUntilIdle()
            awaitConnect(viewModel)
            advanceUntilIdle()

            assertEquals("no such account", viewModel.connectError)
        }

    @Test
    fun `a failed login does not put the error screen on the tab`() =
        runTest {
            Dispatchers.setMain(StandardTestDispatcher(testScheduler))
            val a = conn("a")
            val gameState = GameState()
            val (_, viewModel) = directDashboard(gameState, StandardTestDispatcher(testScheduler))
            viewModel.connect(a)
            advanceUntilIdle()
            awaitConnect(viewModel)
            advanceUntilIdle()

            assertTrue(gameState.screen is GameScreen.Dashboard)
        }

    @Test
    fun `loginOnto records the id on the tab it is given, not on the home tab`() =
        runTest {
            Dispatchers.setMain(StandardTestDispatcher(testScheduler))
            val otherTab = GameState()
            val tabStarterCalls = mutableListOf<GameState>()
            val gameState = GameState()
            val (_, viewModel) =
                directDashboard(
                    gameState,
                    StandardTestDispatcher(testScheduler),
                    tabStarterCalls,
                    autoConnectResult =
                        AutoConnectResult.Success(
                            SimuGameCredentials(host = "127.0.0.1", port = 1, key = "KEY"),
                        ),
                )
            viewModel.loginOnto(conn("b"), otherTab)

            assertEquals("b", otherTab.launchedConnectionId)
            assertNull(gameState.launchedConnectionId)
            assertEquals(listOf(otherTab), tabStarterCalls)
        }

    @Test
    fun `connect still records the last launched connection`() =
        runTest {
            Dispatchers.setMain(StandardTestDispatcher(testScheduler))
            val a = conn("a")
            val gameState = GameState()
            val (appContainer, viewModel) = directDashboard(gameState, StandardTestDispatcher(testScheduler))
            viewModel.connect(a)
            advanceUntilIdle()
            awaitConnect(viewModel)
            advanceUntilIdle()

            assertEquals("a", appContainer.clientSettings.getLastConnectionId())
        }

    @Test
    fun `loginOnto closes the sge client it made`() =
        runTest {
            Dispatchers.setMain(StandardTestDispatcher(testScheduler))
            val closeCalls = mutableListOf<Boolean>()
            val gameState = GameState()
            val (_, viewModel) =
                directDashboard(
                    gameState,
                    StandardTestDispatcher(testScheduler),
                    closeCalls = closeCalls,
                )
            viewModel.loginOnto(conn("a"), gameState)

            assertEquals(1, closeCalls.size)
        }

    @Test
    fun `a failed game start shows the error screen on the tab`() =
        runTest {
            Dispatchers.setMain(StandardTestDispatcher(testScheduler))
            val gameState = GameState()
            val (_, viewModel) =
                directDashboard(
                    gameState,
                    StandardTestDispatcher(testScheduler),
                    autoConnectResult =
                        AutoConnectResult.Success(
                            SimuGameCredentials(host = "127.0.0.1", port = 1, key = "KEY"),
                        ),
                )
            viewModel.connect(conn("a"))
            advanceUntilIdle()
            awaitConnect(viewModel)
            advanceUntilIdle()

            assertTrue(gameState.screen is GameScreen.ErrorState)
            assertNull(viewModel.connectError)
        }

    private class FakeTabs(
        private val alreadyConnectedIds: Set<String> = emptySet(),
    ) : MultiLaunchTabs {
        val opened = mutableListOf<GameState>()
        val selected = mutableListOf<GameState>()
        val discarded = mutableListOf<GameState>()

        override fun alreadyConnected(): Set<String> = alreadyConnectedIds

        override fun openTab(): GameState = GameState(startupConnection = null).also { opened += it }

        override fun select(tab: GameState) {
            selected += tab
        }

        override fun discardTab(tab: GameState) {
            discarded += tab
        }
    }

    private suspend fun multiLaunchViewModel(
        gameState: GameState,
        fakeTabs: FakeTabs,
        ioDispatcher: CoroutineDispatcher,
    ): DashboardViewModel {
        val (_, viewModel) = directDashboard(gameState, ioDispatcher)
        gameState.multiLaunchTabs = fakeTabs
        return viewModel
    }

    @Test
    fun `launchSelected dials the ticked connections in list order`() =
        runTest {
            Dispatchers.setMain(StandardTestDispatcher(testScheduler))
            val a = conn("a")
            val b = conn("b")
            val c = conn("c")
            val gameState = GameState()
            val fakeTabs = FakeTabs()
            val viewModel = multiLaunchViewModel(gameState, fakeTabs, StandardTestDispatcher(testScheduler))
            viewModel.multiLaunch.toggle("a")
            viewModel.multiLaunch.toggle("c")

            viewModel.launchSelected(listOf(a, b, c))
            advanceUntilIdle()

            assertTrue(viewModel.connectError!!.contains("Failed: A (no such account), C (no such account)"))
            assertFalse(viewModel.connectError!!.contains("B"))
        }

    @Test
    fun `launchSelected opens one new tab per launch, the first included`() =
        runTest {
            Dispatchers.setMain(StandardTestDispatcher(testScheduler))
            for (n in 1..3) {
                val gameState = GameState()
                val fakeTabs = FakeTabs()
                val viewModel = multiLaunchViewModel(gameState, fakeTabs, StandardTestDispatcher(testScheduler))
                val conns = (1..n).map { conn("c$it") }
                conns.forEach { viewModel.multiLaunch.toggle(it.id) }

                viewModel.launchSelected(conns)
                advanceUntilIdle()

                assertEquals(n, fakeTabs.opened.size)
            }
        }

    @Test
    fun `no launch logs in on the dashboard tab`() =
        runTest {
            Dispatchers.setMain(StandardTestDispatcher(testScheduler))
            val a = conn("a")
            val c = conn("c")
            val gameState = GameState()
            val fakeTabs = FakeTabs()
            val viewModel = multiLaunchViewModel(gameState, fakeTabs, StandardTestDispatcher(testScheduler))
            viewModel.multiLaunch.toggle("a")
            viewModel.multiLaunch.toggle("c")

            viewModel.launchSelected(listOf(c, a))
            advanceUntilIdle()

            assertNull(gameState.launchedConnectionId)
            assertEquals(listOf("c", "a"), fakeTabs.opened.map { it.launchedConnectionId })
        }

    @Test
    fun `a ticked connection switched to Lich MicroVM is not dialed directly`() =
        runTest {
            Dispatchers.setMain(StandardTestDispatcher(testScheduler))
            val a = conn("a")
            val gameState = GameState()
            val fakeTabs = FakeTabs()
            val viewModel = multiLaunchViewModel(gameState, fakeTabs, StandardTestDispatcher(testScheduler))
            viewModel.multiLaunch.toggle("a")

            val microVm = a.copy(lichVm = true)
            assertEquals(0, viewModel.multiLaunch.tickedCount(listOf(microVm)))
            viewModel.launchSelected(listOf(microVm))
            advanceUntilIdle()

            assertTrue(fakeTabs.opened.isEmpty())
            assertNull(gameState.launchedConnectionId)
            assertEquals("Nothing to launch.", viewModel.connectError)
        }

    @Test
    fun `a batch whose launches all fail closes every tab and selects none`() =
        runTest {
            Dispatchers.setMain(StandardTestDispatcher(testScheduler))
            val a = conn("a")
            val b = conn("b")
            val gameState = GameState()
            val fakeTabs = FakeTabs()
            val viewModel = multiLaunchViewModel(gameState, fakeTabs, StandardTestDispatcher(testScheduler))
            viewModel.multiLaunch.toggle("a")
            viewModel.multiLaunch.toggle("b")

            viewModel.launchSelected(listOf(a, b))
            advanceUntilIdle()

            assertEquals(2, fakeTabs.opened.size)
            assertTrue(fakeTabs.selected.isEmpty())
            assertFalse(fakeTabs.selected.any { it === gameState })
        }

    @Test
    fun `an already connected id is planned out and never dialed`() =
        runTest {
            Dispatchers.setMain(StandardTestDispatcher(testScheduler))
            val a = conn("a")
            val b = conn("b")
            val gameState = GameState()
            val fakeTabs = FakeTabs(alreadyConnectedIds = setOf("b"))
            val viewModel = multiLaunchViewModel(gameState, fakeTabs, StandardTestDispatcher(testScheduler))
            viewModel.multiLaunch.toggle("a")
            viewModel.multiLaunch.toggle("b")

            viewModel.launchSelected(listOf(a, b))
            advanceUntilIdle()

            assertTrue(viewModel.connectError!!.contains("Skipped: B (already connected)"))
            assertFalse(fakeTabs.opened.any { it.launchedConnectionId == "b" })
        }

    @Test
    fun `launchSelected keeps the tick of a launch that did not connect`() =
        runTest {
            Dispatchers.setMain(StandardTestDispatcher(testScheduler))
            val a = conn("a")
            val gameState = GameState()
            val fakeTabs = FakeTabs()
            val viewModel = multiLaunchViewModel(gameState, fakeTabs, StandardTestDispatcher(testScheduler))
            viewModel.multiLaunch.toggle("a")

            viewModel.launchSelected(listOf(a))
            advanceUntilIdle()

            assertTrue(viewModel.connectError!!.contains("Failed: A (no such account)"))
            assertEquals(setOf("a"), viewModel.multiLaunch.selectedIds)
        }

    @Test
    fun `a batch drops the tick of each launch that connected and keeps the others`() =
        runTest {
            Dispatchers.setMain(StandardTestDispatcher(testScheduler))
            val a = conn("a")
            val b = conn("b")
            val c = conn("c")
            val never = CompletableDeferred<LaunchOutcome>()
            val gameState = GameState()
            val fakeTabs = FakeTabs()
            val viewModel = multiLaunchViewModel(gameState, fakeTabs, StandardTestDispatcher(testScheduler))
            viewModel.multiLaunch.toggle("a")
            viewModel.multiLaunch.toggle("b")
            viewModel.multiLaunch.toggle("c")

            viewModel.launchPlan(MultiLaunchPlan(listOf(a, b, c), emptyList())) { connection ->
                when (connection.id) {
                    "a" -> LaunchOutcome.Connected
                    "b" -> LaunchOutcome.Failed("wrong password")
                    else -> never.await()
                }
            }
            advanceTimeBy(2 * MULTI_LAUNCH_GAP_MS)
            runCurrent()
            viewModel.cancelConnect()
            advanceUntilIdle()

            assertEquals(setOf("b", "c"), viewModel.multiLaunch.selectedIds)
        }

    @Test
    fun `a cancelled batch keeps the ticks of every launch that did not connect`() =
        runTest {
            Dispatchers.setMain(StandardTestDispatcher(testScheduler))
            val a = conn("a")
            val b = conn("b")
            val never = CompletableDeferred<LaunchOutcome>()
            val gameState = GameState()
            val fakeTabs = FakeTabs()
            val viewModel = multiLaunchViewModel(gameState, fakeTabs, StandardTestDispatcher(testScheduler))
            viewModel.multiLaunch.toggle("a")
            viewModel.multiLaunch.toggle("b")

            viewModel.launchPlan(MultiLaunchPlan(listOf(a, b), emptyList())) { never.await() }
            runCurrent()
            viewModel.cancelConnect()
            advanceUntilIdle()

            assertEquals(setOf("a", "b"), viewModel.multiLaunch.selectedIds)
        }

    @Test
    fun `launchSelected keeps the ticks and dials nothing while a connect is busy`() =
        runTest {
            Dispatchers.setMain(StandardTestDispatcher(testScheduler))
            val a = conn("a")
            val gameState = GameState()
            val fakeTabs = FakeTabs()
            val viewModel = multiLaunchViewModel(gameState, fakeTabs, StandardTestDispatcher(testScheduler))
            viewModel.multiLaunch.toggle("a")
            val never = CompletableDeferred<LaunchOutcome>()
            viewModel.launchPlan(MultiLaunchPlan(listOf(conn("x")), emptyList())) { never.await() }

            viewModel.launchSelected(listOf(a))

            assertTrue(fakeTabs.opened.isEmpty())
            assertEquals(setOf("a"), viewModel.multiLaunch.selectedIds)
            viewModel.cancelConnect()
            advanceUntilIdle()
        }

    @Test
    fun `launchSelected does nothing when the window has no group`() =
        runTest {
            Dispatchers.setMain(StandardTestDispatcher(testScheduler))
            val a = conn("a")
            val gameState = GameState()
            val (_, viewModel) = directDashboard(gameState, StandardTestDispatcher(testScheduler))
            viewModel.multiLaunch.toggle("a")

            viewModel.launchSelected(listOf(a))

            assertNull(viewModel.connectError)
            assertEquals(setOf("a"), viewModel.multiLaunch.selectedIds)
        }

    @Test
    fun `toLaunchOutcome maps Started to Connected`() {
        assertEquals(
            LaunchOutcome.Connected,
            DashboardViewModel.LoginResult.Started.toLaunchOutcome(),
        )
    }

    @Test
    fun `toLaunchOutcome maps a failure to Failed with the same text`() {
        assertEquals(
            LaunchOutcome.Failed("x"),
            DashboardViewModel.LoginResult.AutoConnectFailed("x").toLaunchOutcome(),
        )
        assertEquals(
            LaunchOutcome.Failed("y"),
            DashboardViewModel.LoginResult.GameFailed("y").toLaunchOutcome(),
        )
    }

    @Test
    fun `the single-connect reason is the same text the batch shows`() =
        runTest {
            Dispatchers.setMain(StandardTestDispatcher(testScheduler))
            val a = conn("a")
            val gameState = GameState()
            val fakeTabs = FakeTabs()
            val viewModel = multiLaunchViewModel(gameState, fakeTabs, StandardTestDispatcher(testScheduler))
            viewModel.connect(a)
            advanceUntilIdle()
            awaitConnect(viewModel)
            advanceUntilIdle()
            assertEquals("no such account", viewModel.connectError)

            viewModel.multiLaunch.toggle("a")
            viewModel.launchSelected(listOf(a))
            advanceUntilIdle()

            assertEquals("Failed: A (no such account)", viewModel.connectError)
        }

    @Test
    fun `deleteConnection drops the tick of the deleted connection`() =
        runTest {
            Dispatchers.setMain(StandardTestDispatcher(testScheduler))
            val gameState = GameState()
            val fakeTabs = FakeTabs()
            val viewModel = multiLaunchViewModel(gameState, fakeTabs, StandardTestDispatcher(testScheduler))
            viewModel.multiLaunch.toggle("a")
            viewModel.multiLaunch.toggle("b")

            viewModel.deleteConnection("a")
            advanceUntilIdle()

            assertEquals(setOf("b"), viewModel.multiLaunch.selectedIds)
        }

    @Test
    fun `deleteConnection of an unticked connection keeps every tick`() =
        runTest {
            Dispatchers.setMain(StandardTestDispatcher(testScheduler))
            val gameState = GameState()
            val fakeTabs = FakeTabs()
            val viewModel = multiLaunchViewModel(gameState, fakeTabs, StandardTestDispatcher(testScheduler))
            viewModel.multiLaunch.toggle("a")
            viewModel.multiLaunch.toggle("b")

            viewModel.deleteConnection("zz")
            advanceUntilIdle()

            assertEquals(setOf("a", "b"), viewModel.multiLaunch.selectedIds)
        }

    @Test
    fun `deleteMudMobileConnection drops the tick of the deleted connection`() =
        runTest {
            Dispatchers.setMain(StandardTestDispatcher(testScheduler))
            val gameState = GameState()
            val fakeTabs = FakeTabs()
            val viewModel = multiLaunchViewModel(gameState, fakeTabs, StandardTestDispatcher(testScheduler))
            viewModel.multiLaunch.toggle("a")
            viewModel.multiLaunch.toggle("b")

            viewModel.deleteMudMobileConnection(conn("a"))
            advanceUntilIdle()

            assertEquals(setOf("b"), viewModel.multiLaunch.selectedIds)
        }

    @Test
    fun `a new tab whose login fails is discarded through the batch`() =
        runTest {
            Dispatchers.setMain(StandardTestDispatcher(testScheduler))
            val a = conn("a")
            val b = conn("b")
            val gameState = GameState()
            val fakeTabs = FakeTabs()
            val viewModel = multiLaunchViewModel(gameState, fakeTabs, StandardTestDispatcher(testScheduler))
            viewModel.multiLaunch.toggle("a")
            viewModel.multiLaunch.toggle("b")

            viewModel.launchSelected(listOf(a, b))
            advanceUntilIdle()

            assertEquals(2, fakeTabs.discarded.size)
            assertEquals(fakeTabs.opened, fakeTabs.discarded)
            assertTrue(fakeTabs.discarded.none { it === gameState })
        }
}
