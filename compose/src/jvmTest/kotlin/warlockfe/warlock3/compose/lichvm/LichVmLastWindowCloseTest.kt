package warlockfe.warlock3.compose.lichvm

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withTimeout
import warlockfe.warlock3.compose.GameConnectResult
import warlockfe.warlock3.compose.LichVmCharacter
import warlockfe.warlock3.compose.LichVmSession
import warlockfe.warlock3.compose.LichVmSocketAgent
import warlockfe.warlock3.compose.createLichVmGameHandle
import warlockfe.warlock3.compose.deleteTestDir
import warlockfe.warlock3.compose.lichvm.fixtures.AgentScript
import warlockfe.warlock3.compose.lichvm.fixtures.FakeLichVmAgent
import warlockfe.warlock3.compose.lichvm.fixtures.StopResponse
import warlockfe.warlock3.compose.lichvm.fixtures.withFakeLichVmAgent
import warlockfe.warlock3.compose.model.GameScreen
import warlockfe.warlock3.compose.model.GameState
import warlockfe.warlock3.compose.newLichVmHttpClient
import warlockfe.warlock3.compose.testAppContainer
import warlockfe.warlock3.core.lichvm.LichVmDb3SyncSettings
import warlockfe.warlock3.core.lichvm.LichVmDb3SyncWriter
import warlockfe.warlock3.core.lichvm.LichVmUploads
import java.nio.file.Files
import java.util.Base64
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class LichVmLastWindowCloseTest {
    private lateinit var dir: java.nio.file.Path

    @BeforeTest
    fun setUp() {
        dir = Files.createTempDirectory("lichvm-last-window-close-test")
        Dispatchers.setMain(Dispatchers.Unconfined)
    }

    @AfterTest
    fun tearDown() {
        Dispatchers.resetMain()
        deleteTestDir(dir)
    }

    @Test
    fun lastWindowCloseWaitsForGatedStoppedAndSavesDatabaseBeforeExit() =
        runBlocking {
            withTimeout(20_000) {
                val target = dir.resolve("lich.db3")
                val original = sqliteBytes("original")
                val remote = sqliteBytes("remote")
                Files.write(target, original)
                val gate = CompletableDeferred<Unit>()
                val warnings = CopyOnWriteArrayList<String>()
                val script =
                    AgentScript(
                        stopResponse = StopResponse.Stopped(encode(remote), gate = gate),
                        exitOnGameQuit = true,
                    )
                val httpClient = newLichVmHttpClient(Dispatchers.IO)
                val container =
                    testAppContainer(
                        dir = dir,
                        ioDispatcher = Dispatchers.IO,
                        lichVmClientFactory = { httpClient },
                        lichVmDb3SyncHandler = LichVmDb3SyncWriter(Dispatchers.IO),
                    )
                var agent: LichVmSocketAgent? = null
                val exited = CompletableDeferred<Unit>()
                try {
                    // Initialize the container's Lich VM client slot with the same client the socket
                    // uses, so container.close() releases it just as app teardown does.
                    container.createLichVmApi("https://lich.example.test")
                    withFakeLichVmAgent(script) { fake ->
                        val socketAgent =
                            LichVmSocketAgent(
                                httpClient = { httpClient },
                                scope = container.externalScope,
                                requestId = { "request-1" },
                                onSyncWarning = { warnings += it },
                            )
                        agent = socketAgent
                        socketAgent.configureSyncBack(
                            LichVmDb3SyncSettings(enabled = true, databasePath = target.toString()),
                            LichVmDb3SyncWriter(Dispatchers.IO),
                        )
                        socketAgent.connect(
                            LichVmSession(
                                id = "session-1",
                                websocketUrl = fake.url,
                                token = FakeLichVmAgent.DEFAULT_TOKEN,
                            ),
                        )
                        socketAgent.start(
                            LichVmCharacter(
                                name = "TestCharacter",
                                gameCode = "GS3",
                                frontend = "stormfront",
                                sal = listOf("GAME=STORM", "GAMECODE=GS3", "KEY=test-key"),
                            ),
                            LichVmUploads(),
                        )
                        socketAgent.awaitStarted()
                        val gameState = GameState(startupConnection = null)
                        val handle =
                            createLichVmGameHandle(
                                agent = socketAgent,
                                reconnect = { GameConnectResult.Failure("not tested here") },
                                starter = container.gameViewModelFactory.starter(gameState),
                                warlockClientFactory = container.warlockClientFactory,
                                windowRegistryFactory = container.windowRegistryFactory,
                            )
                        assertEquals(Unit, handle.value)
                        val game = assertIs<GameScreen.ConnectedGameState>(gameState.screen).viewModel

                        val exit =
                            launch(Dispatchers.Default) {
                                // Closing the last window, then app teardown, as the desktop does.
                                game.close()
                                container.close()
                                exited.complete(Unit)
                            }
                        fake.awaitStop()
                        assertFalse(exit.isCompleted, "exit returned before the stopped reply")
                        assertFalse(exited.isCompleted, "exit finished before the stopped reply")
                        assertContentEquals(original, Files.readAllBytes(target))
                        assertFalse(Files.exists(target.resolveSibling("lich.db3.bak")))

                        gate.complete(Unit)
                        withTimeout(5_000) { exit.join() }

                        assertTrue(exited.isCompleted)
                        assertContentEquals(remote, Files.readAllBytes(target))
                        assertContentEquals(original, Files.readAllBytes(target.resolveSibling("lich.db3.bak")))
                        assertTrue(warnings.isEmpty(), "unexpected warnings: $warnings")
                        socketAgent.close()
                    }
                } finally {
                    gate.complete(Unit)
                    if (!exited.isCompleted) runCatching { container.close() }
                    agent?.let { runCatching { it.close() } }
                    httpClient.close()
                }
            }
        }

    private fun encode(bytes: ByteArray): String = Base64.getEncoder().encodeToString(bytes)

    private fun sqliteBytes(label: String): ByteArray = SQLITE_HEADER + label.encodeToByteArray()

    private companion object {
        val SQLITE_HEADER = "SQLite format 3\u0000".encodeToByteArray()
    }
}
