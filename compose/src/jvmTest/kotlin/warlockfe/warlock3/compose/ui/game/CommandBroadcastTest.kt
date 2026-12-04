package warlockfe.warlock3.compose.ui.game

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import warlockfe.warlock3.compose.AppContainer
import warlockfe.warlock3.compose.GameConnection
import warlockfe.warlock3.compose.deleteTestDir
import warlockfe.warlock3.compose.model.GameScreen
import warlockfe.warlock3.compose.model.GameState
import warlockfe.warlock3.compose.model.broadcastToConnected
import warlockfe.warlock3.compose.testAppContainer
import warlockfe.warlock3.core.window.WindowRegistry
import java.nio.file.Files
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class CommandBroadcastTest {
    private lateinit var dir: java.nio.file.Path

    @BeforeTest
    fun setUp() {
        dir = Files.createTempDirectory("command-broadcast-test")
    }

    @AfterTest
    fun tearDown() {
        Dispatchers.resetMain()
        deleteTestDir(dir)
    }

    private class LoggingClient(
        windowRegistry: WindowRegistry,
        private val name: String,
        private val log: MutableList<String>,
    ) : FakeWarlockClient(windowRegistry) {
        override suspend fun sendCommand(line: String) = super.sendCommand(line).also { log += "$name:$line" }
    }

    private suspend fun appContainer(ioDispatcher: CoroutineDispatcher): AppContainer = testAppContainer(dir, ioDispatcher)

    private fun runContainerTest(block: suspend TestScope.(AppContainer) -> Unit) =
        runTest {
            Dispatchers.setMain(StandardTestDispatcher(testScheduler))
            val app = appContainer(StandardTestDispatcher(testScheduler))
            try {
                block(app)
            } finally {
                app.externalScope.cancel()
                val job = app.externalScope.coroutineContext[Job]
                val deadline = System.nanoTime() + 5_000_000_000L
                while (job?.isCompleted == false && System.nanoTime() < deadline) {
                    advanceUntilIdle()
                    if (!job.isCompleted) Thread.sleep(5)
                }
                app.close()
                advanceUntilIdle()
            }
        }

    private suspend fun TestScope.connectedTab(
        container: AppContainer,
        name: String,
        log: MutableList<String>,
    ): Pair<GameState, LoggingClient> {
        val windowRegistry = container.windowRegistryFactory.create()
        val client = LoggingClient(windowRegistry, name, log)
        val gameState = GameState()

        container.gameViewModelFactory.start(
            connection = GameConnection(client, windowRegistry, key = "key", reconnect = null),
            gameState = gameState,
        )
        advanceUntilIdle()
        assertTrue(gameState.screen is GameScreen.ConnectedGameState)
        return gameState to client
    }

    @Test
    fun everyConnectedTabGetsTheCommandOnceInTabOrder() =
        runContainerTest { container ->
            val log = mutableListOf<String>()
            val (a, _) = connectedTab(container, "A", log)
            val (b, _) = connectedTab(container, "B", log)
            val (c, _) = connectedTab(container, "C", log)

            broadcastToConnected(listOf(a, b, c), "look")

            assertEquals(listOf("A:look", "B:look", "C:look"), log)
        }

    @Test
    fun aDashboardTabGetsNothing() =
        runContainerTest { container ->
            val log = mutableListOf<String>()
            val (a, _) = connectedTab(container, "A", log)
            val dashboard = GameState()

            broadcastToConnected(listOf(dashboard, a), "look")

            assertEquals(listOf("A:look"), log)
        }

    @Test
    fun aLostTabGetsNothingAndTheOthersStillDo() =
        runContainerTest { container ->
            val log = mutableListOf<String>()
            val (a, _) = connectedTab(container, "A", log)
            val (b, bClient) = connectedTab(container, "B", log)
            val (c, _) = connectedTab(container, "C", log)

            bClient.disconnected.value = true

            broadcastToConnected(listOf(a, b, c), "look")

            assertEquals(listOf("A:look", "C:look"), log)
        }

    @Test
    fun aClosingTabGetsNothing() =
        runContainerTest { container ->
            val log = mutableListOf<String>()
            val (a, _) = connectedTab(container, "A", log)
            val (b, _) = connectedTab(container, "B", log)

            b.beginClose()

            broadcastToConnected(listOf(a, b), "look")

            assertEquals(listOf("A:look"), log)
        }

    @Test
    fun anEmptyGroupIsANoOp() =
        runContainerTest {
            val log = mutableListOf<String>()

            broadcastToConnected(emptyList(), "look")

            assertTrue(log.isEmpty())
        }
}
