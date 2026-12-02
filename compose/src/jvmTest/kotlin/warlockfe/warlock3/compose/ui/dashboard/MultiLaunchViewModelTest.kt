package warlockfe.warlock3.compose.ui.dashboard

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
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
import warlockfe.warlock3.compose.model.GameState
import warlockfe.warlock3.compose.testAppContainer
import warlockfe.warlock3.core.sge.ConnectionProxySettings
import warlockfe.warlock3.core.sge.SgeSettings
import warlockfe.warlock3.core.sge.StoredConnection
import java.nio.file.Files
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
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
            assertTrue(viewModel.connectError!!.contains("Launched: A, C"))
        }

    @Test
    fun `only one dial is in flight at any time`() =
        runTest {
            Dispatchers.setMain(StandardTestDispatcher(testScheduler))
            val a = conn("a")
            val b = conn("b")
            var inFlight = 0
            var maxInFlight = 0
            val (_, viewModel) = dashboard(GameState(), StandardTestDispatcher(testScheduler))
            viewModel.launchPlan(MultiLaunchPlan(listOf(a, b), emptyList())) {
                inFlight++
                if (inFlight > maxInFlight) maxInFlight = inFlight
                try {
                    delay(10)
                    LaunchOutcome.Connected
                } finally {
                    inFlight--
                }
            }
            advanceUntilIdle()

            assertEquals(1, maxInFlight)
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
}
