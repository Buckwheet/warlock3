package warlockfe.warlock3.compose.lichvm

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withTimeout
import warlockfe.warlock3.compose.GameConnectResult
import warlockfe.warlock3.compose.GameStarter
import warlockfe.warlock3.compose.LichVmConnectUseCase
import warlockfe.warlock3.compose.LichVmSession
import warlockfe.warlock3.compose.LichVmSessionApi
import warlockfe.warlock3.compose.LichVmSocketAgent
import warlockfe.warlock3.compose.createLichVmGameHandle
import warlockfe.warlock3.compose.deleteTestDir
import warlockfe.warlock3.compose.lichvm.fixtures.AgentEvent
import warlockfe.warlock3.compose.lichvm.fixtures.AgentScript
import warlockfe.warlock3.compose.lichvm.fixtures.FakeAgentWire
import warlockfe.warlock3.compose.lichvm.fixtures.FakeLichVmAgent
import warlockfe.warlock3.compose.lichvm.fixtures.ReceivedBinary
import warlockfe.warlock3.compose.lichvm.fixtures.withFakeLichVmAgent
import warlockfe.warlock3.compose.newLichVmHttpClient
import warlockfe.warlock3.compose.testAppContainer
import warlockfe.warlock3.core.client.WarlockClient
import warlockfe.warlock3.core.lichvm.LichVmUploadPreparer
import warlockfe.warlock3.core.prefs.LichVmSettings
import warlockfe.warlock3.core.sge.ConnectionProxySettings
import warlockfe.warlock3.core.sge.SgeSettings
import warlockfe.warlock3.core.sge.StoredConnection
import warlockfe.warlock3.core.window.WindowRegistry
import warlockfe.warlock3.wrayth.network.WraythClient
import java.nio.file.Files
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * Drives the production connect use case, remote game client and WebSocket transport against the
 * loopback fake agent, asserting the game-side byte stream the agent receives.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class RemoteGameSessionTest {
    private lateinit var dir: java.nio.file.Path

    @BeforeTest
    fun setUp() {
        dir = Files.createTempDirectory("lichvm-remote-game-test")
        Dispatchers.setMain(Dispatchers.Unconfined)
    }

    @AfterTest
    fun tearDown() {
        Dispatchers.resetMain()
        deleteTestDir(dir)
    }

    @Test
    fun `remote game receives exactly one command without a legacy handshake`() =
        remoteGameTest(
            block = { agent, client ->
                assertTrue(agent.drainBinary().isEmpty(), "remote startup sent game bytes")

                client.sendCommandDirect("look")
                val first = agent.awaitBinary()
                assertEquals(FakeAgentWire.GAME_CHANNEL, first.channel)
                assertContentEquals("look\n".encodeToByteArray(), first.payload)
            },
            verify = { agent ->
                val stream = gameStreamBytes(agent.receivedMessages)
                assertContentEquals("look\n".encodeToByteArray(), stream)
            },
        )

    @Test
    fun `queued command path receives exactly one command without a legacy handshake`() =
        remoteGameTest(
            block = { agent, client ->
                assertTrue(agent.drainBinary().isEmpty(), "remote startup sent game bytes")

                client.sendCommand("look")
                val first = agent.awaitBinary()
                assertEquals(FakeAgentWire.GAME_CHANNEL, first.channel)
                assertContentEquals("look\n".encodeToByteArray(), first.payload)
            },
            verify = { agent ->
                val stream = gameStreamBytes(agent.receivedMessages)
                assertContentEquals("look\n".encodeToByteArray(), stream)
            },
        )

    @Test
    fun `each remote command is sent once and keeps its own prefix`() =
        remoteGameTest(
            block = { agent, client ->
                assertTrue(agent.drainBinary().isEmpty(), "remote startup sent game bytes")

                client.sendCommandDirect("look")
                val first = agent.awaitBinary()
                client.sendCommandDirect("say hi")
                val second = agent.awaitBinary()

                assertContentEquals("look\n".encodeToByteArray(), first.payload)
                assertContentEquals("say hi\n".encodeToByteArray(), second.payload)
            },
            verify = { agent ->
                val stream = gameStreamBytes(agent.receivedMessages)
                assertContentEquals("look\nsay hi\n".encodeToByteArray(), stream)
            },
        )

    @Test
    fun `startup logs stay off the game command stream`() =
        remoteGameTest(
            script =
                AgentScript(
                    startupEvents =
                        listOf(
                            AgentEvent.Log("Starting Lich"),
                        ),
                    runningEvents =
                        listOf(
                            AgentEvent.Log("Agent ready"),
                        ),
                ),
            block = { agent, client ->
                assertTrue(agent.drainBinary().isEmpty(), "remote startup sent game bytes")

                client.sendCommandDirect("look")
                val first = agent.awaitBinary()
                assertEquals(FakeAgentWire.GAME_CHANNEL, first.channel)
                assertContentEquals("look\n".encodeToByteArray(), first.payload)
            },
            verify = { agent ->
                val stream = gameStreamBytes(agent.receivedMessages)
                assertContentEquals("look\n".encodeToByteArray(), stream)
            },
        )

    private fun remoteGameTest(
        script: AgentScript = AgentScript(),
        block: suspend (FakeLichVmAgent, WarlockClient) -> Unit,
        verify: suspend (FakeLichVmAgent) -> Unit,
    ) {
        runBlocking {
            withTimeout(TEST_TIMEOUT_MILLIS) {
                val httpClient = newLichVmHttpClient(Dispatchers.IO)
                val container = testAppContainer(dir, Dispatchers.IO)
                try {
                    withFakeLichVmAgent(script) { fakeAgent ->
                        var socketAgent: LichVmSocketAgent? = null
                        var gameClient: WarlockClient? = null
                        var windowRegistry: WindowRegistry? = null
                        val settings =
                            LichVmSettings(
                                baseUrl = "https://lich.example.com",
                                controlToken = "test-control-token",
                            )
                        val useCase =
                            LichVmConnectUseCase(
                                api =
                                    object : LichVmSessionApi {
                                        override suspend fun createSession(settings: LichVmSettings): LichVmSession =
                                            LichVmSession(
                                                id = "session-1",
                                                websocketUrl = fakeAgent.url,
                                                token = FakeLichVmAgent.DEFAULT_TOKEN,
                                            )
                                    },
                                settingsProvider = { settings },
                                uploadPreparer = LichVmUploadPreparer.NONE,
                                authenticate = { _, _, _ ->
                                    listOf(
                                        "GAME=STORM",
                                        "GAMECODE=GS3",
                                        "GAMEHOST=127.0.0.1",
                                        "GAMEPORT=10024",
                                        "KEY=test-sge-key",
                                    )
                                },
                                createAgent = {
                                    LichVmSocketAgent(
                                        httpClient = { httpClient },
                                        scope = container.externalScope,
                                    ).also { socketAgent = it }
                                },
                                createGame = { agent, reconnect, starter ->
                                    createLichVmGameHandle(
                                        agent = agent,
                                        reconnect = reconnect,
                                        starter = starter,
                                        warlockClientFactory = container.warlockClientFactory,
                                        windowRegistryFactory = container.windowRegistryFactory,
                                    )
                                },
                            )
                        val starter =
                            GameStarter { connection ->
                                gameClient = connection.client
                                windowRegistry = connection.windowRegistry
                                (connection.client as WraythClient).connectRemote()
                                true
                            }
                        try {
                            val result =
                                useCase(
                                    sgeSettings =
                                        SgeSettings(
                                            host = "127.0.0.1",
                                            port = 1,
                                            certificate = ByteArray(0),
                                            secure = false,
                                        ),
                                    connection =
                                        StoredConnection(
                                            id = "gs3:test",
                                            name = "Test",
                                            username = "acct",
                                            password = "password",
                                            character = "TestCharacter",
                                            code = "GS3",
                                            proxySettings = ConnectionProxySettings.NONE,
                                            lichVm = true,
                                        ),
                                    password = "password",
                                    starter = starter,
                                )
                            assertEquals(GameConnectResult.Started, result)
                            assertNotNull(socketAgent)
                            val client = assertNotNull(gameClient)
                            block(fakeAgent, client)
                        } finally {
                            try {
                                gameClient?.close()
                            } finally {
                                try {
                                    windowRegistry?.close()
                                } finally {
                                    socketAgent?.close()
                                }
                            }
                            if (gameClient != null && fakeAgent.startRequestCount > 0) {
                                fakeAgent.awaitStop()
                                fakeAgent.awaitDisconnected()
                            }
                            if (gameClient != null) {
                                verify(fakeAgent)
                            }
                        }
                    }
                } finally {
                    httpClient.close()
                }
            }
        }
    }

    private fun gameStreamBytes(messages: List<ReceivedBinary>): ByteArray =
        messages
            .filter { it.channel == FakeAgentWire.GAME_CHANNEL }
            .fold(byteArrayOf()) { bytes, message -> bytes + message.payload }

    private companion object {
        const val TEST_TIMEOUT_MILLIS = 20_000L
    }
}
