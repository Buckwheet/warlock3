package warlockfe.warlock3.compose.lichvm

import io.ktor.client.HttpClient
import io.ktor.client.engine.cio.CIO
import io.ktor.client.plugins.websocket.WebSockets
import io.ktor.client.plugins.websocket.webSocket
import io.ktor.client.request.bearerAuth
import io.ktor.client.request.get
import io.ktor.http.HttpStatusCode
import io.ktor.websocket.Frame
import io.ktor.websocket.readBytes
import io.ktor.websocket.readText
import io.ktor.websocket.send
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import warlockfe.warlock3.compose.lichvm.fixtures.AgentEvent
import warlockfe.warlock3.compose.lichvm.fixtures.AgentScript
import warlockfe.warlock3.compose.lichvm.fixtures.FakeAgentWire
import warlockfe.warlock3.compose.lichvm.fixtures.FakeLichVmAgent
import warlockfe.warlock3.compose.lichvm.fixtures.withFakeLichVmAgent
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertIs

class FakeLichVmAgentTest {
    @Test
    fun `wire encoding matches protocol literals`() {
        assertEquals("""{"type":"started"}""", FakeAgentWire.started())
        assertEquals(
            """{"type":"started","request_id":"request-1"}""",
            FakeAgentWire.started("request-1"),
        )
        assertEquals(
            """{"type":"error","message":"Invalid synthetic SAL"}""",
            FakeAgentWire.error("Invalid synthetic SAL"),
        )
        assertEquals(
            """{"type":"exit","character":"Aether","code":0}""",
            FakeAgentWire.exit("Aether", 0),
        )
        assertContentEquals(
            byteArrayOf(FakeAgentWire.GAME_CHANNEL.toByte(), 'l'.code.toByte(), '\r'.code.toByte(), '\n'.code.toByte()),
            FakeAgentWire.binary(FakeAgentWire.GAME_CHANNEL, "l\r\n".encodeToByteArray()),
        )
        assertContentEquals(
            byteArrayOf(FakeAgentWire.LOG_CHANNEL.toByte(), 'o'.code.toByte(), 'k'.code.toByte()),
            FakeAgentWire.log("ok"),
        )
    }

    @Test
    fun `correct bearer token upgrades and logs may arrive before started`() =
        runBlocking {
            withTimeout(10_000) {
                val script =
                    AgentScript(
                        startupEvents =
                            listOf(
                                AgentEvent.Log("Loading Lich"),
                                AgentEvent.Log("Connecting to game"),
                            ),
                    )

                withFakeLichVmAgent(script) { agent ->
                    client().use { client ->
                        client.webSocket(
                            urlString = agent.url,
                            request = { bearerAuth(FakeLichVmAgent.DEFAULT_TOKEN) },
                        ) {
                            send("""{"request_id":"request-1","characters":[],"type":"start"}""")

                            val first = decodeLog(incoming.receive())
                            assertEquals("Loading Lich", first)

                            val second = decodeLog(incoming.receive())
                            assertEquals("Connecting to game", second)

                            assertEquals(
                                """{"type":"started","request_id":"request-1"}""",
                                incoming.receive().readControl(),
                            )

                            val start = agent.awaitStart()
                            assertEquals("start", FakeAgentWire.type(start))
                            assertEquals("request-1", FakeAgentWire.requestId(start))

                            send("""{"type":"stop"}""")
                            agent.awaitStop()
                        }
                    }
                }
            }
        }

    @Test
    fun `missing token is rejected with 401 before any start is processed`() =
        runBlocking {
            withTimeout(10_000) {
                withFakeLichVmAgent { agent ->
                    client().use { client ->
                        val response = client.get(agent.httpUrl)

                        assertEquals(HttpStatusCode.Unauthorized, response.status)
                        assertEquals(0, agent.startRequestCount)
                        assertEquals(listOf(null), agent.observedAuthorizations)
                    }
                }
            }
        }

    @Test
    fun `incorrect token is rejected with 401 before any start is processed`() =
        runBlocking {
            withTimeout(10_000) {
                withFakeLichVmAgent { agent ->
                    client().use { client ->
                        val response =
                            client.get(agent.httpUrl) {
                                bearerAuth("wrong-agent-token")
                            }

                        assertEquals(HttpStatusCode.Unauthorized, response.status)
                        assertEquals(0, agent.startRequestCount)
                        assertEquals(listOf("Bearer wrong-agent-token"), agent.observedAuthorizations)
                    }
                }
            }
        }

    @Test
    fun `binary payload is preserved without a game handshake`() =
        runBlocking {
            withTimeout(10_000) {
                withFakeLichVmAgent { agent ->
                    client().use { client ->
                        client.webSocket(
                            urlString = agent.url,
                            request = { bearerAuth(FakeLichVmAgent.DEFAULT_TOKEN) },
                        ) {
                            send("""{"request_id":"request-1","characters":[],"type":"start"}""")

                            assertEquals(
                                """{"type":"started","request_id":"request-1"}""",
                                incoming.receive().readControl(),
                            )

                            send(
                                Frame.Binary(
                                    fin = true,
                                    data =
                                        FakeAgentWire.binary(
                                            FakeAgentWire.GAME_CHANNEL,
                                            "look\r\n".encodeToByteArray(),
                                        ),
                                ),
                            )

                            val received = agent.awaitBinary()

                            assertEquals(FakeAgentWire.GAME_CHANNEL, received.channel)
                            assertContentEquals("look\r\n".encodeToByteArray(), received.payload)
                        }
                    }
                }
            }
        }

    @Test
    fun `startup failure sends error instead of started`() =
        runBlocking {
            withTimeout(10_000) {
                val script = AgentScript(startupError = "Invalid synthetic SAL")

                withFakeLichVmAgent(script) { agent ->
                    client().use { client ->
                        client.webSocket(
                            urlString = agent.url,
                            request = { bearerAuth(FakeLichVmAgent.DEFAULT_TOKEN) },
                        ) {
                            send("""{"request_id":"request-1","characters":[],"type":"start"}""")

                            assertEquals(
                                """{"type":"error","message":"Invalid synthetic SAL"}""",
                                incoming.receive().readControl(),
                            )
                        }
                    }
                }
            }
        }

    @Test
    fun `game output preserves split and merged application records`() =
        runBlocking {
            withTimeout(10_000) {
                val chunks =
                    listOf(
                        "<pro",
                        "mpt>ready</prompt>\r\nRoom",
                        " one\r\nRoom two\r\n",
                    )
                val script =
                    AgentScript(
                        runningEvents =
                            chunks.map { chunk ->
                                AgentEvent.Binary(
                                    channel = FakeAgentWire.GAME_CHANNEL,
                                    payload = chunk.encodeToByteArray(),
                                )
                            },
                    )

                withFakeLichVmAgent(script) { agent ->
                    client().use { client ->
                        client.webSocket(
                            urlString = agent.url,
                            request = { bearerAuth(FakeLichVmAgent.DEFAULT_TOKEN) },
                        ) {
                            send("""{"request_id":"request-1","characters":[],"type":"start"}""")
                            assertEquals(
                                """{"type":"started","request_id":"request-1"}""",
                                incoming.receive().readControl(),
                            )

                            val output =
                                buildString {
                                    repeat(chunks.size) {
                                        val frame = assertIs<Frame.Binary>(incoming.receive())
                                        val message = FakeAgentWire.decodeBinary(frame.readBytes())

                                        assertEquals(FakeAgentWire.GAME_CHANNEL, message.channel)
                                        append(message.payload.decodeToString())
                                    }
                                }

                            assertEquals(
                                "<prompt>ready</prompt>\r\nRoom one\r\nRoom two\r\n",
                                output,
                            )
                        }
                    }
                }
            }
        }

    @Test
    fun `empty binary message returns a protocol error without breaking the session`() =
        runBlocking {
            withTimeout(10_000) {
                withFakeLichVmAgent { agent ->
                    client().use { client ->
                        client.webSocket(
                            urlString = agent.url,
                            request = { bearerAuth(FakeLichVmAgent.DEFAULT_TOKEN) },
                        ) {
                            send("""{"request_id":"request-1","characters":[],"type":"start"}""")
                            assertEquals(
                                """{"type":"started","request_id":"request-1"}""",
                                incoming.receive().readControl(),
                            )

                            send(Frame.Binary(fin = true, data = ByteArray(0)))
                            assertEquals(
                                """{"type":"error","message":"Missing channel"}""",
                                incoming.receive().readControl(),
                            )

                            send(
                                Frame.Binary(
                                    fin = true,
                                    data =
                                        FakeAgentWire.binary(
                                            FakeAgentWire.GAME_CHANNEL,
                                            "ok\r\n".encodeToByteArray(),
                                        ),
                                ),
                            )
                            val received = agent.awaitBinary()
                            assertEquals(FakeAgentWire.GAME_CHANNEL, received.channel)
                            assertContentEquals("ok\r\n".encodeToByteArray(), received.payload)
                        }
                    }
                }
            }
        }

    @Test
    fun `started control echoes the request id`() =
        runBlocking {
            withTimeout(10_000) {
                withFakeLichVmAgent { agent ->
                    client().use { client ->
                        client.webSocket(
                            urlString = agent.url,
                            request = { bearerAuth(FakeLichVmAgent.DEFAULT_TOKEN) },
                        ) {
                            send("""{"request_id":"synthetic-request","characters":[],"type":"start"}""")

                            val started = incoming.receive().readControl()
                            val json = Json.parseToJsonElement(started).jsonObject
                            assertEquals("started", json.getValue("type").jsonPrimitive.content)
                            assertEquals(
                                "synthetic-request",
                                json.getValue("request_id").jsonPrimitive.content,
                            )
                        }
                    }
                }
            }
        }

    private fun client(): HttpClient =
        HttpClient(CIO) {
            install(WebSockets)
        }

    private fun Frame.readControl(): String = assertIs<Frame.Text>(this).readText()

    private fun decodeLog(frame: Frame): String {
        val text = assertIs<Frame.Binary>(frame)
        val message = FakeAgentWire.decodeBinary(text.readBytes())
        assertEquals(FakeAgentWire.LOG_CHANNEL, message.channel)
        return message.payload.decodeToString()
    }
}
