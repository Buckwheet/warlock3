package warlockfe.warlock3.compose.lichvm

import io.ktor.client.HttpClient
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import warlockfe.warlock3.compose.LichVmAgentException
import warlockfe.warlock3.compose.LichVmCharacter
import warlockfe.warlock3.compose.LichVmSession
import warlockfe.warlock3.compose.LichVmSocketAgent
import warlockfe.warlock3.compose.lichvm.fixtures.AgentEvent
import warlockfe.warlock3.compose.lichvm.fixtures.AgentScript
import warlockfe.warlock3.compose.lichvm.fixtures.FakeAgentWire
import warlockfe.warlock3.compose.lichvm.fixtures.FakeLichVmAgent
import warlockfe.warlock3.compose.lichvm.fixtures.withFakeLichVmAgent
import warlockfe.warlock3.compose.newLichVmHttpClient
import warlockfe.warlock3.core.lichvm.LichVmStartRequest
import warlockfe.warlock3.core.lichvm.LichVmUploads
import warlockfe.warlock3.wrayth.network.LichVmException
import warlockfe.warlock3.wrayth.network.LichVmSocket
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import warlockfe.warlock3.core.lichvm.LichVmCharacter as CoreLichVmCharacter

/**
 * Exercises the production LichVM transport and orchestration agent seam against the real loopback
 * [FakeLichVmAgent], including its bearer-auth rejection, startup ordering and channel framing.
 */
class LichVmAgentTransportTest {
    @Test
    fun `wrong token fails startup before any start request is processed`() =
        transportTest { httpClient, scope ->
            withFakeLichVmAgent { agent ->
                val clientAgent =
                    LichVmSocketAgent(
                        httpClient = { httpClient },
                        scope = scope,
                        requestId = { "request-1" },
                    )
                clientAgent.connect(
                    LichVmSession(
                        id = "session-1",
                        websocketUrl = agent.url,
                        token = "wrong-session-token",
                    ),
                )

                assertFailsWith<LichVmAgentException> {
                    clientAgent.start(agentCharacter(), LichVmUploads())
                }

                assertEquals(0, agent.startRequestCount)
                assertEquals(listOf("Bearer wrong-session-token"), agent.observedAuthorizations)
            }
        }

    @Test
    fun `startup waits for started while preserving ordered startup logs`() =
        transportTest { httpClient, scope ->
            val gate = kotlinx.coroutines.CompletableDeferred<Unit>()
            val logs = CopyOnWriteArrayList<String>()
            val script =
                AgentScript(
                    startupEvents =
                        listOf(
                            AgentEvent.Log("Starting Lich"),
                            AgentEvent.Log("Loading scripts"),
                        ),
                    startupGate = gate,
                )

            withFakeLichVmAgent(script) { agent ->
                val clientAgent =
                    LichVmSocketAgent(
                        httpClient = { httpClient },
                        scope = scope,
                        onLog = { logs += it },
                        requestId = { "request-1" },
                    )
                clientAgent.connect(
                    LichVmSession(
                        id = "session-1",
                        websocketUrl = agent.url,
                        token = FakeLichVmAgent.DEFAULT_TOKEN,
                    ),
                )

                val starting = async { clientAgent.start(agentCharacter(), LichVmUploads()) }

                withTimeout(AWAIT_TIMEOUT_MILLIS) {
                    while (logs.size < 2) delay(10)
                }
                assertEquals(listOf("Starting Lich", "Loading scripts"), logs.toList())
                assertFalse(starting.isCompleted, "startup completed before started was sent")

                val start = agent.awaitStart()
                assertEquals("start", FakeAgentWire.type(start))
                assertEquals("request-1", FakeAgentWire.requestId(start))
                assertEquals(listOf("Bearer fake-agent-token"), agent.observedAuthorizations)

                gate.complete(Unit)
                starting.await()
                clientAgent.awaitStarted()

                assertEquals(listOf("Starting Lich", "Loading scripts"), logs.toList())
                clientAgent.close()
                agent.awaitStop()
                agent.awaitDisconnected()
            }
        }

    @Test
    fun `startup error fails with the agent message`() =
        transportTest { httpClient, scope ->
            val script = AgentScript(startupError = "Invalid synthetic SAL")

            withFakeLichVmAgent(script) { agent ->
                val failure =
                    assertFailsWith<LichVmException> {
                        LichVmSocket.connect(
                            client = httpClient,
                            scope = scope,
                            wsUrl = agent.url,
                            sessionToken = FakeLichVmAgent.DEFAULT_TOKEN,
                            request = startRequest(),
                        )
                    }

                assertEquals("Invalid synthetic SAL", failure.message)
                assertEquals(1, agent.startRequestCount)
            }
        }

    @Test
    fun `agent error before started fails the production agent seam`() =
        transportTest { httpClient, scope ->
            val script = AgentScript(startupError = "Invalid synthetic SAL")

            withFakeLichVmAgent(script) { agent ->
                val clientAgent =
                    LichVmSocketAgent(
                        httpClient = { httpClient },
                        scope = scope,
                        requestId = { "request-1" },
                    )
                clientAgent.connect(
                    LichVmSession(
                        id = "session-1",
                        websocketUrl = agent.url,
                        token = FakeLichVmAgent.DEFAULT_TOKEN,
                    ),
                )

                assertFailsWith<LichVmAgentException> {
                    clientAgent.start(agentCharacter(), LichVmUploads())
                }
                assertEquals(1, agent.startRequestCount)
            }
        }

    @Test
    fun `socket close before started fails startup without hanging`() =
        transportTest { httpClient, scope ->
            val script =
                AgentScript(
                    startupEvents =
                        listOf(
                            AgentEvent.Log("Starting Lich"),
                            AgentEvent.Close,
                        ),
                )

            withFakeLichVmAgent(script) { agent ->
                val failure =
                    assertFailsWith<LichVmException> {
                        LichVmSocket.connect(
                            client = httpClient,
                            scope = scope,
                            wsUrl = agent.url,
                            sessionToken = FakeLichVmAgent.DEFAULT_TOKEN,
                            request = startRequest(),
                        )
                    }

                assertEquals("Lich MicroVM disconnected before startup", failure.message)
            }
        }

    @Test
    fun `cancelling a gated startup closes the connection and releases resources`() =
        transportTest { httpClient, scope ->
            val gate = kotlinx.coroutines.CompletableDeferred<Unit>()
            val script =
                AgentScript(
                    startupEvents = listOf(AgentEvent.Log("Starting Lich")),
                    startupGate = gate,
                )

            withFakeLichVmAgent(script) { agent ->
                val clientAgent =
                    LichVmSocketAgent(
                        httpClient = { httpClient },
                        scope = scope,
                        requestId = { "request-1" },
                    )
                clientAgent.connect(
                    LichVmSession(
                        id = "session-1",
                        websocketUrl = agent.url,
                        token = FakeLichVmAgent.DEFAULT_TOKEN,
                    ),
                )

                val starting = async { clientAgent.start(agentCharacter(), LichVmUploads()) }
                withTimeout(AWAIT_TIMEOUT_MILLIS) { agent.awaitStart() }
                assertFalse(starting.isCompleted)

                starting.cancelAndJoin()
                agent.awaitDisconnected()

                assertTrue(starting.isCancelled)
            }
        }

    @Test
    fun `close sends a single stop and releases the connection`() =
        transportTest { httpClient, scope ->
            withFakeLichVmAgent { agent ->
                val clientAgent = startAgent(agent, httpClient, scope)
                val socket = clientAgent.socket

                clientAgent.close()
                clientAgent.close()

                agent.awaitStop()
                agent.awaitDisconnected()
                assertTrue(socket.isClosed)
                assertEquals(1, agent.stopRequestCount)
            }
        }

    @Test
    fun `game data before started is rejected rather than buffered`() =
        transportTest { httpClient, scope ->
            val script =
                AgentScript(
                    startupEvents =
                        listOf(
                            AgentEvent.Log("Starting Lich"),
                            AgentEvent.Binary(
                                channel = FakeAgentWire.GAME_CHANNEL,
                                payload = "too early\r\n".encodeToByteArray(),
                            ),
                        ),
                )

            withFakeLichVmAgent(script) { agent ->
                val failure =
                    assertFailsWith<LichVmException> {
                        LichVmSocket.connect(
                            client = httpClient,
                            scope = scope,
                            wsUrl = agent.url,
                            sessionToken = FakeLichVmAgent.DEFAULT_TOKEN,
                            request = startRequest(),
                        )
                    }

                assertEquals("Game data received before agent startup", failure.message)
            }
        }

    @Test
    fun `multi character start opens a socket per character channel and routes logs by index`() =
        transportTest { httpClient, scope ->
            val logs = CopyOnWriteArrayList<String>()
            val script =
                AgentScript(
                    runningEvents =
                        listOf(
                            AgentEvent.Binary(channel = 2, payload = "second\r\n".encodeToByteArray()),
                            AgentEvent.Binary(channel = 3, payload = "second-log".encodeToByteArray()),
                        ),
                )
            withFakeLichVmAgent(script) { agent ->
                val clientAgent =
                    LichVmSocketAgent(
                        httpClient = { httpClient },
                        scope = scope,
                        onLog = { line -> logs += line },
                        requestId = { "request-1" },
                    )
                clientAgent.connect(
                    LichVmSession(
                        id = "session-1",
                        websocketUrl = agent.url,
                        token = FakeLichVmAgent.DEFAULT_TOKEN,
                    ),
                )
                val second =
                    agentCharacter().let {
                        LichVmCharacter(
                            name = "Second",
                            gameCode = it.gameCode,
                            frontend = it.frontend,
                            sal = it.sal,
                        )
                    }
                clientAgent.start(listOf(agentCharacter(), second), LichVmUploads())
                clientAgent.awaitStarted()
                try {
                    val start = agent.observedStartRequests.single()
                    assertEquals(2, start.getValue("characters").jsonArray.size)
                    assertEquals("second", clientAgent.socket(1).readLine())
                    clientAgent.socket(1).write("look\r\n")
                    val received = agent.awaitBinary()
                    assertEquals(2, received.channel)
                    assertEquals("look\r\n", received.payload.decodeToString())
                    assertTrue(logs.contains("second-log"))
                    assertFalse(clientAgent.socket(0).isClosed)
                } finally {
                    clientAgent.close()
                }
            }
        }

    @Test
    fun `interleaved game and log channels are demultiplexed`() =
        transportTest { httpClient, scope ->
            val logs = CopyOnWriteArrayList<String>()
            val script =
                AgentScript(
                    runningEvents =
                        listOf(
                            AgentEvent.Binary(
                                channel = FakeAgentWire.GAME_CHANNEL,
                                payload = "one\r\n".encodeToByteArray(),
                            ),
                            AgentEvent.Binary(
                                channel = UNKNOWN_CHANNEL,
                                payload = "not game output\r\n".encodeToByteArray(),
                            ),
                            AgentEvent.Log("agent log — 世界"),
                            AgentEvent.Binary(
                                channel = FakeAgentWire.GAME_CHANNEL,
                                payload = "two\r\n".encodeToByteArray(),
                            ),
                        ),
                )

            withFakeLichVmAgent(script) { agent ->
                val socket =
                    LichVmSocket.connect(
                        client = httpClient,
                        scope = scope,
                        wsUrl = agent.url,
                        sessionToken = FakeLichVmAgent.DEFAULT_TOKEN,
                        request = startRequest(),
                        onLog = { logs += it },
                    )
                try {
                    assertEquals("one", socket.readLine())
                    assertEquals("two", socket.readLine())
                    assertEquals(listOf("agent log — 世界"), logs.toList())
                } finally {
                    socket.close()
                }
            }
        }

    @Test
    fun `multiple records in one game payload are all delivered`() =
        transportTest { httpClient, scope ->
            val script =
                AgentScript(
                    runningEvents =
                        listOf(
                            AgentEvent.Binary(
                                channel = FakeAgentWire.GAME_CHANNEL,
                                payload = "Room one\r\nRoom two\r\n".encodeToByteArray(),
                            ),
                        ),
                )

            withFakeLichVmAgent(script) { agent ->
                val socket = startSocket(agent, httpClient, scope)
                try {
                    assertEquals("Room one", socket.readLine())
                    assertEquals("Room two", socket.readLine())
                } finally {
                    socket.close()
                }
            }
        }

    @Test
    fun `one game record split across payloads is reconstructed`() =
        transportTest { httpClient, scope ->
            val script =
                AgentScript(
                    runningEvents =
                        listOf(
                            AgentEvent.Binary(
                                channel = FakeAgentWire.GAME_CHANNEL,
                                payload = byteArrayOf('A'.code.toByte(), 0x92.toByte()),
                            ),
                            AgentEvent.Binary(
                                channel = FakeAgentWire.GAME_CHANNEL,
                                payload = "B\r".encodeToByteArray(),
                            ),
                            AgentEvent.Binary(
                                channel = FakeAgentWire.GAME_CHANNEL,
                                payload = "\nsecond line\n".encodeToByteArray(),
                            ),
                        ),
                )

            withFakeLichVmAgent(script) { agent ->
                val socket = startSocket(agent, httpClient, scope)
                try {
                    assertEquals("A’B", socket.readLine())
                    assertEquals("second line", socket.readLine())
                } finally {
                    socket.close()
                }
            }
        }

    @Test
    fun `peer close ends the game stream without reporting a local close`() =
        transportTest { httpClient, scope ->
            val script =
                AgentScript(
                    runningEvents =
                        listOf(
                            AgentEvent.Binary(
                                channel = FakeAgentWire.GAME_CHANNEL,
                                payload = "welcome\r\n".encodeToByteArray(),
                            ),
                            AgentEvent.Close,
                        ),
                )

            withFakeLichVmAgent(script) { agent ->
                val clientAgent = startAgent(agent, httpClient, scope)
                val socket = clientAgent.socket

                assertEquals("welcome", withTimeout(AWAIT_TIMEOUT_MILLIS) { socket.readLine() })
                assertNull(withTimeout(AWAIT_TIMEOUT_MILLIS) { socket.readLine() })
                assertFalse(socket.isClosed)
                agent.awaitDisconnected()

                clientAgent.close()
                assertTrue(socket.isClosed)
            }
        }

    @Test
    fun `peer exit ends the game stream without a local close`() =
        transportTest { httpClient, scope ->
            val script =
                AgentScript(
                    runningEvents =
                        listOf(
                            AgentEvent.Binary(
                                channel = FakeAgentWire.GAME_CHANNEL,
                                payload = "bye\r\n".encodeToByteArray(),
                            ),
                            AgentEvent.Exit(character = "TestCharacter", code = 0),
                        ),
                )

            withFakeLichVmAgent(script) { agent ->
                val socket = startSocket(agent, httpClient, scope)
                try {
                    assertEquals("bye", withTimeout(AWAIT_TIMEOUT_MILLIS) { socket.readLine() })
                    assertNull(withTimeout(AWAIT_TIMEOUT_MILLIS) { socket.readLine() })
                    assertFalse(socket.isClosed)
                } finally {
                    socket.close()
                }
                assertTrue(socket.isClosed)
            }
        }

    private suspend fun startAgent(
        agent: FakeLichVmAgent,
        httpClient: HttpClient,
        scope: CoroutineScope,
    ): LichVmSocketAgent {
        val clientAgent =
            LichVmSocketAgent(
                httpClient = { httpClient },
                scope = scope,
                requestId = { "request-1" },
            )
        clientAgent.connect(
            LichVmSession(
                id = "session-1",
                websocketUrl = agent.url,
                token = FakeLichVmAgent.DEFAULT_TOKEN,
            ),
        )
        clientAgent.start(agentCharacter(), LichVmUploads())
        clientAgent.awaitStarted()
        return clientAgent
    }

    private suspend fun startSocket(
        agent: FakeLichVmAgent,
        httpClient: HttpClient,
        scope: CoroutineScope,
    ): LichVmSocket =
        LichVmSocket.connect(
            client = httpClient,
            scope = scope,
            wsUrl = agent.url,
            sessionToken = FakeLichVmAgent.DEFAULT_TOKEN,
            request = startRequest(),
        )

    private fun agentCharacter() =
        LichVmCharacter(
            name = "TestCharacter",
            gameCode = "GS3",
            frontend = "stormfront",
            sal =
                listOf(
                    "GAME=STORM",
                    "GAMECODE=GS3",
                    "GAMEHOST=127.0.0.1",
                    "GAMEPORT=10024",
                    "KEY=test-key",
                ),
        )

    private fun startRequest() =
        LichVmStartRequest(
            requestId = "request-1",
            characters =
                listOf(
                    CoreLichVmCharacter(
                        name = "TestCharacter",
                        gameCode = "GS3",
                        sal = listOf("GAME=STORM", "GAMECODE=GS3", "KEY=test-key"),
                    ),
                ),
        )

    private fun transportTest(block: suspend CoroutineScope.(HttpClient, CoroutineScope) -> Unit) =
        runBlocking {
            withTimeout(TEST_TIMEOUT_MILLIS) {
                coroutineScope {
                    val httpClient = newLichVmHttpClient(Dispatchers.IO)
                    val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
                    try {
                        block(httpClient, scope)
                    } finally {
                        scope.cancel()
                        httpClient.close()
                    }
                }
            }
        }

    private companion object {
        const val UNKNOWN_CHANNEL = 9
        const val AWAIT_TIMEOUT_MILLIS = 5_000L
        const val TEST_TIMEOUT_MILLIS = 15_000L
    }
}
