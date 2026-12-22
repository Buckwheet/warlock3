package warlockfe.warlock3.compose

import io.ktor.client.HttpClient
import io.ktor.server.application.install
import io.ktor.server.engine.embeddedServer
import io.ktor.server.routing.routing
import io.ktor.server.websocket.DefaultWebSocketServerSession
import io.ktor.server.websocket.webSocket
import io.ktor.websocket.CloseReason
import io.ktor.websocket.Frame
import io.ktor.websocket.close
import io.ktor.websocket.readText
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import warlockfe.warlock3.compose.model.GameScreen
import warlockfe.warlock3.compose.model.GameState
import warlockfe.warlock3.compose.ui.window.ComposeTextStream
import warlockfe.warlock3.compose.ui.window.StreamLine
import warlockfe.warlock3.compose.ui.window.StreamTextLine
import warlockfe.warlock3.core.client.ClientPromptEvent
import warlockfe.warlock3.core.client.WarlockClient
import warlockfe.warlock3.core.lichvm.LichVmUploads
import java.nio.file.Files
import java.util.Collections
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds
import io.ktor.server.cio.CIO as ServerCIO
import io.ktor.server.websocket.WebSockets as ServerWebSockets

@OptIn(ExperimentalCoroutinesApi::class)
class LichVmLogRoutingTest {
    private lateinit var dir: java.nio.file.Path

    @BeforeTest
    fun setUp() {
        dir = Files.createTempDirectory("lichvm-log-routing-test")
    }

    @AfterTest
    fun tearDown() {
        Dispatchers.resetMain()
        deleteTestDir(dir)
    }

    @Test
    fun productionWiringDeliversLogsToDebugHistoryForAWindowOpenedLater() = verifyLogRouting(closePeerBeforeAttach = false)

    @Test
    fun fastPeerDisconnectStillDrainsStartupLogsIntoDebugHistory() = verifyLogRouting(closePeerBeforeAttach = true)

    private fun verifyLogRouting(closePeerBeforeAttach: Boolean) =
        runBlocking {
            Dispatchers.setMain(Dispatchers.Unconfined)
            val clientFrames = CopyOnWriteArrayList<String>()
            val server =
                embeddedServer(ServerCIO, port = 0) {
                    install(ServerWebSockets)
                    routing {
                        webSocket("/v1/ws") {
                            serveAgent(clientFrames, closeAfterStartup = closePeerBeforeAttach)
                        }
                    }
                }.start(wait = false)
            val httpClient = newLichVmHttpClient(Dispatchers.IO)
            val container = testAppContainer(dir, Dispatchers.IO)
            try {
                val port =
                    server.engine
                        .resolvedConnectors()
                        .first()
                        .port
                val gameState = GameState(startupConnection = null)
                val agentLogs = Collections.synchronizedList(mutableListOf<String>())
                val promptEvents = CopyOnWriteArrayList<ClientPromptEvent>()
                val agent =
                    LichVmSocketAgent(
                        httpClient = { httpClient },
                        scope = container.externalScope,
                        onLog = { line -> agentLogs += line },
                        requestId = { "request-1" },
                    )
                agent.connect(
                    LichVmSession(
                        id = "session-1",
                        websocketUrl = "ws://127.0.0.1:$port/v1/ws",
                        token = "fake-session-token",
                    ),
                )
                agent.start(
                    LichVmCharacter(
                        name = "TestCharacter",
                        gameCode = "GS3",
                        frontend = "stormfront",
                        sal = listOf("GAME=GS3", "KEY=fake-sge-key"),
                    ),
                    LichVmUploads(),
                )
                var gameClient: WarlockClient? = null
                val realStarter = container.gameViewModelFactory.starter(gameState)
                val starter =
                    GameStarter { connection ->
                        gameClient = connection.client
                        collectPromptOutput(container, connection.client, promptEvents)
                        realStarter.start(connection).also { started ->
                            if (started && closePeerBeforeAttach) {
                                withTimeout(10.seconds) {
                                    connection.client.disconnected.first { it }
                                }
                            }
                        }
                    }
                val handle =
                    createLichVmGameHandle(
                        agent = agent,
                        reconnect = { GameConnectResult.Failure("not tested here") },
                        starter = starter,
                        warlockClientFactory = container.warlockClientFactory,
                        windowRegistryFactory = container.windowRegistryFactory,
                    )
                assertEquals(Unit, handle.value)

                val debugStream = assertIs<ComposeTextStream>(gameClient!!.getStream("debug"))
                // Nothing subscribed to the Debug stream during startup: the logs must sit in its
                // bounded history for a Debug window opened after login.
                withTimeout(10.seconds) {
                    while (
                        promptEvents.isEmpty() ||
                        !debugStream.lines.value.texts().containsAll(
                            listOf("Starting Lich...", """<prompt time="99999">&gt;</prompt>"""),
                        )
                    ) {
                        delay(10)
                    }
                }
                // A subscriber attaching after startup reads the buffered agent logs.
                val buffered = debugStream.lines.first().texts()
                assertTrue("Starting Lich..." in buffered)
                assertTrue("""<prompt time="99999">&gt;</prompt>""" in buffered)
                // No key or frontend handshake reached the agent from the remote client.
                delay(200)
                assertTrue(clientFrames.isEmpty(), "remote client sent frames: $clientFrames")
                assertEquals(listOf("Starting Lich...", """<prompt time="99999">&gt;</prompt>"""), agentLogs)
                // Only the game-channel prompt was parsed; the XML-shaped log stayed a log line.
                assertEquals(1, promptEvents.size)

                val game = assertIs<GameScreen.ConnectedGameState>(gameState.screen).viewModel
                game.close()
            } finally {
                httpClient.close()
                server.stop(gracePeriodMillis = 0, timeoutMillis = 1_000)
            }
        }

    private suspend fun DefaultWebSocketServerSession.serveAgent(
        clientFrames: MutableList<String>,
        closeAfterStartup: Boolean,
    ) {
        val start = incoming.receive() as Frame.Text
        val requestId =
            Json
                .parseToJsonElement(start.readText())
                .jsonObject
                .getValue("request_id")
                .jsonPrimitive.content
        send(Frame.Binary(true, byteArrayOf(1) + "Starting Lich...".encodeToByteArray()))
        send(Frame.Text("""{"type":"started","request_id":"$requestId"}"""))
        send(Frame.Binary(true, byteArrayOf(1) + """<prompt time="99999">&gt;</prompt>""".encodeToByteArray()))
        val gamePrompt = """<prompt time="12345">&gt;</prompt>""" + "\n"
        send(Frame.Binary(fin = true, data = byteArrayOf(0) + gamePrompt.encodeToByteArray()))
        if (closeAfterStartup) {
            close(CloseReason(CloseReason.Codes.NORMAL, "done"))
            return
        }
        while (isActive) {
            val frame = incoming.receiveCatching().getOrNull() ?: break
            clientFrames += frame.toString()
            val stop =
                frame is Frame.Text &&
                    runCatching {
                        Json
                            .parseToJsonElement(frame.readText())
                            .jsonObject["type"]
                            ?.jsonPrimitive
                            ?.content
                    }.getOrNull() == "stop"
            if (stop) send(Frame.Text("""{"type":"stopped"}"""))
        }
    }

    private fun collectPromptOutput(
        container: AppContainer,
        client: WarlockClient,
        promptEvents: MutableList<ClientPromptEvent>,
    ) {
        container.externalScope.launch(Dispatchers.Unconfined, start = CoroutineStart.UNDISPATCHED) {
            client.eventFlow.collect { event ->
                if (event is ClientPromptEvent) promptEvents += event
            }
        }
    }

    private fun List<StreamLine>.texts(): List<String?> = map { (it as? StreamTextLine)?.text?.text }
}
