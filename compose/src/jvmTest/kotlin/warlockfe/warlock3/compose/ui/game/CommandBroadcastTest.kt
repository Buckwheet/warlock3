@file:OptIn(ExperimentalCoroutinesApi::class)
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
import warlockfe.warlock3.compose.model.CommandBroadcast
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

private class LoggingClient(
    windowRegistry: WindowRegistry,
    private val name: String,
    private val log: MutableList<String>,
) : FakeWarlockClient(windowRegistry) {
    override suspend fun sendCommand(line: String) = super.sendCommand(line).also { log += "$name:$line" }
}

private suspend fun appContainer(dir: java.nio.file.Path, ioDispatcher: CoroutineDispatcher): AppContainer =
    testAppContainer(dir, ioDispatcher)

private fun runContainerTest(dir: java.nio.file.Path, block: suspend TestScope.(AppContainer) -> Unit) =
    runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val app = appContainer(dir, StandardTestDispatcher(testScheduler))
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

    @Test
    fun everyConnectedTabGetsTheCommandOnceInTabOrder() =
        runContainerTest(dir) { container ->
            val log = mutableListOf<String>()
            val (a, _) = connectedTab(container, "A", log)
            val (b, _) = connectedTab(container, "B", log)
            val (c, _) = connectedTab(container, "C", log)

            broadcastToConnected(listOf(a, b, c), "look")

            assertEquals(listOf("A:look", "B:look", "C:look"), log)
        }

    @Test
    fun aDashboardTabGetsNothing() =
        runContainerTest(dir) { container ->
            val log = mutableListOf<String>()
            val (a, _) = connectedTab(container, "A", log)
            val dashboard = GameState()

            broadcastToConnected(listOf(dashboard, a), "look")

            assertEquals(listOf("A:look"), log)
        }

    @Test
    fun aLostTabGetsNothingAndTheOthersStillDo() =
        runContainerTest(dir) { container ->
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
        runContainerTest(dir) { container ->
            val log = mutableListOf<String>()
            val (a, _) = connectedTab(container, "A", log)
            val (b, _) = connectedTab(container, "B", log)

            b.beginClose()

            broadcastToConnected(listOf(a, b), "look")

            assertEquals(listOf("A:look"), log)
        }

    @Test
    fun anEmptyGroupIsANoOp() =
        runContainerTest(dir) {
            val log = mutableListOf<String>()

            broadcastToConnected(emptyList(), "look")

            assertTrue(log.isEmpty())
        }
}

@OptIn(ExperimentalCoroutinesApi::class)
class GameViewModelCommandTest {
    private lateinit var dir: java.nio.file.Path

    @BeforeTest
    fun setUp() {
        dir = Files.createTempDirectory("game-view-model-command-test")
    }

    @AfterTest
    fun tearDown() {
        Dispatchers.resetMain()
        deleteTestDir(dir)
    }

    private class RecordingBroadcast : CommandBroadcast {
        val sent = mutableListOf<String>()
        override suspend fun broadcastCommand(command: String) { sent += command }
    }

    @Test
    fun aSlashAllTypedInATabGoesToItsGroup() =
        runContainerTest(dir) { container ->
            val log = mutableListOf<String>()
            val (gameState, client) = connectedTab(container, "A", log)
            val recording = RecordingBroadcast()
            gameState.commandBroadcast = recording
            val viewModel = (gameState.screen as GameScreen.ConnectedGameState).viewModel

            viewModel.sendCommand("/all look")
            advanceUntilIdle()

            assertEquals(listOf("look"), recording.sent)
            assertTrue(client.sentCommands.isEmpty())
        }

    @Test
    fun aLoneTabSendsAnAllPayloadToItself() =
        runContainerTest(dir) { container ->
            val log = mutableListOf<String>()
            val (gameState, client) = connectedTab(container, "A", log)
            val viewModel = (gameState.screen as GameScreen.ConnectedGameState).viewModel

            viewModel.sendCommand("/all look")
            advanceUntilIdle()

            assertEquals(listOf("look"), client.sentCommands)
        }

    @Test
    fun aPlainLineIsNotBroadcast() =
        runContainerTest(dir) { container ->
            val log = mutableListOf<String>()
            val (gameState, client) = connectedTab(container, "A", log)
            val recording = RecordingBroadcast()
            gameState.commandBroadcast = recording
            val viewModel = (gameState.screen as GameScreen.ConnectedGameState).viewModel

            viewModel.sendCommand("look")
            advanceUntilIdle()

            assertTrue(recording.sent.isEmpty())
            assertEquals(listOf("look"), client.sentCommands)
        }

    @Test
    fun aSlashAllWithNoCommandReachesNoGroup() =
        runContainerTest(dir) { container ->
            val log = mutableListOf<String>()
            val (gameState, client) = connectedTab(container, "A", log)
            val recording = RecordingBroadcast()
            gameState.commandBroadcast = recording
            val viewModel = (gameState.screen as GameScreen.ConnectedGameState).viewModel

            viewModel.sendCommand("/all")
            advanceUntilIdle()

            assertTrue(recording.sent.isEmpty())
            assertTrue(client.sentCommands.isEmpty())
        }
}
