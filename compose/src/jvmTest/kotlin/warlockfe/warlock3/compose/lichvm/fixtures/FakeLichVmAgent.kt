package warlockfe.warlock3.compose.lichvm.fixtures

import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationCallPipeline
import io.ktor.server.application.call
import io.ktor.server.application.install
import io.ktor.server.cio.CIO
import io.ktor.server.engine.embeddedServer
import io.ktor.server.request.header
import io.ktor.server.request.path
import io.ktor.server.response.respond
import io.ktor.server.routing.routing
import io.ktor.server.websocket.DefaultWebSocketServerSession
import io.ktor.server.websocket.WebSockets
import io.ktor.server.websocket.webSocket
import io.ktor.websocket.CloseReason
import io.ktor.websocket.Frame
import io.ktor.websocket.close
import io.ktor.websocket.readBytes
import io.ktor.websocket.readText
import io.ktor.websocket.send
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonObject
import java.io.Closeable
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * A deterministic, loopback-only WebSocket server implementing the agent-facing subset of LichVM
 * protocol v1 for tests.
 *
 * It binds 127.0.0.1 on an ephemeral port, rejects requests without the configured bearer token
 * before upgrading, records the client's start frame, game-channel binary frames and stop request,
 * and sends only what its [AgentScript] tells it to. Waits are bounded so a broken client fails a
 * test instead of hanging it.
 */
internal class FakeLichVmAgent(
    private val script: AgentScript = AgentScript(),
    private val token: String = DEFAULT_TOKEN,
) : Closeable {
    private val startRequests = CopyOnWriteArrayList<JsonObject>()
    private val authorizations = CopyOnWriteArrayList<String?>()
    private val startReceived = CompletableDeferred<JsonObject>()
    private val stopReceived = CompletableDeferred<Unit>()
    private val disconnected = CompletableDeferred<Unit>()
    private val received = Channel<ReceivedBinary>(Channel.UNLIMITED)
    private val receivedHistory = CopyOnWriteArrayList<ReceivedBinary>()
    private val starts = AtomicInteger(0)
    private val stops = AtomicInteger(0)

    private val server =
        embeddedServer(
            factory = CIO,
            host = "127.0.0.1",
            port = 0,
        ) {
            install(WebSockets)
            intercept(ApplicationCallPipeline.Plugins) {
                if (call.request.path() == FakeAgentWire.PATH) {
                    val authorization = call.request.header(HttpHeaders.Authorization)
                    authorizations += authorization
                    if (authorization != "Bearer $token") {
                        call.respond(HttpStatusCode.Unauthorized)
                        finish()
                    }
                }
            }
            routing {
                webSocket(FakeAgentWire.PATH) {
                    serveConnection()
                }
            }
        }

    lateinit var url: String
        private set

    val httpUrl: String
        get() = url.replaceFirst("ws://", "http://")

    val startRequestCount: Int
        get() = starts.get()

    val stopRequestCount: Int
        get() = stops.get()

    val observedAuthorizations: List<String?>
        get() = authorizations.toList()

    val observedStartRequests: List<JsonObject>
        get() = startRequests.toList()

    val receivedMessages: List<ReceivedBinary>
        get() = receivedHistory.toList()

    suspend fun start() {
        server.start(wait = false)
        val port =
            server.engine
                .resolvedConnectors()
                .single()
                .port
        url = "ws://127.0.0.1:$port${FakeAgentWire.PATH}"
    }

    suspend fun awaitStart(): JsonObject =
        withTimeout(AWAIT_TIMEOUT_MILLIS) {
            startReceived.await()
        }

    suspend fun awaitStop() {
        withTimeout(AWAIT_TIMEOUT_MILLIS) {
            stopReceived.await()
        }
    }

    suspend fun awaitDisconnected() {
        withTimeout(AWAIT_TIMEOUT_MILLIS) {
            disconnected.await()
        }
    }

    suspend fun awaitBinary(): ReceivedBinary =
        withTimeout(AWAIT_TIMEOUT_MILLIS) {
            received.receive()
        }

    fun drainBinary(): List<ReceivedBinary> =
        buildList {
            while (true) {
                val message = received.tryReceive().getOrNull() ?: break
                add(message)
            }
        }

    private suspend fun DefaultWebSocketServerSession.serveConnection() {
        val sendMutex = Mutex()
        val started = AtomicBoolean(false)
        try {
            coroutineScope {
                var startupJob: Job? = null
                try {
                    for (frame in incoming) {
                        when (frame) {
                            is Frame.Text -> {
                                val control =
                                    runCatching {
                                        FakeAgentWire.parseControl(frame.readText())
                                    }.getOrNull()
                                when (control?.let(FakeAgentWire::type)) {
                                    "start" -> {
                                        if (starts.incrementAndGet() > 1) {
                                            sendText(sendMutex, FakeAgentWire.error("Already started"))
                                            continue
                                        }
                                        val request = checkNotNull(control)
                                        startRequests += request
                                        startReceived.complete(request)
                                        startupJob =
                                            launch {
                                                val keepOpen =
                                                    runStartup(
                                                        request = request,
                                                        sendMutex = sendMutex,
                                                        started = started,
                                                    )
                                                if (!keepOpen) {
                                                    closeScripted()
                                                }
                                            }
                                    }

                                    "stop" -> {
                                        stops.incrementAndGet()
                                        stopReceived.complete(Unit)
                                        startupJob?.cancel()
                                        when (val response = script.stopResponse) {
                                            is StopResponse.Stopped -> {
                                                response.gate?.await()
                                                sendText(
                                                    sendMutex,
                                                    FakeAgentWire.stopped(
                                                        requestId =
                                                            if (response.echoRequestId) {
                                                                FakeAgentWire.requestId(control)
                                                            } else {
                                                                response.requestId
                                                            },
                                                        lichDb3Base64 = response.lichDb3Base64,
                                                    ),
                                                )
                                                return@coroutineScope
                                            }

                                            StopResponse.NoReply -> {
                                                continue
                                            }

                                            StopResponse.CloseWithoutReply -> {
                                                return@coroutineScope
                                            }
                                        }
                                    }

                                    else -> {
                                        sendText(
                                            sendMutex,
                                            FakeAgentWire.error("Unknown control message"),
                                        )
                                    }
                                }
                            }

                            is Frame.Binary -> {
                                val bytes = frame.readBytes()
                                if (bytes.isEmpty()) {
                                    sendText(sendMutex, FakeAgentWire.error("Missing channel"))
                                    continue
                                }
                                val message = FakeAgentWire.decodeBinary(bytes)
                                when {
                                    !started.get() -> {
                                        sendText(
                                            sendMutex,
                                            FakeAgentWire.error("Session not started"),
                                        )
                                    }

                                    message.channel != FakeAgentWire.GAME_CHANNEL &&
                                        message.channel != FakeAgentWire.LOG_CHANNEL -> {
                                        sendText(
                                            sendMutex,
                                            FakeAgentWire.error("Unknown channel"),
                                        )
                                    }

                                    else -> {
                                        receivedHistory += message
                                        received.send(message)
                                        if (
                                            script.exitOnGameQuit &&
                                            message.channel == FakeAgentWire.GAME_CHANNEL &&
                                            message.payload.decodeToString().trim() == "quit"
                                        ) {
                                            sendText(sendMutex, FakeAgentWire.exit())
                                        }
                                    }
                                }
                            }

                            is Frame.Close -> {
                                break
                            }

                            else -> {}
                        }
                    }
                } finally {
                    startupJob?.cancel()
                }
            }
        } finally {
            disconnected.complete(Unit)
        }
    }

    private suspend fun DefaultWebSocketServerSession.runStartup(
        request: JsonObject,
        sendMutex: Mutex,
        started: AtomicBoolean,
    ): Boolean {
        for (event in script.startupEvents) {
            if (!sendEvent(event, sendMutex)) return false
        }

        script.startupGate?.await()

        val error = script.startupError
        if (error != null) {
            sendText(sendMutex, FakeAgentWire.error(error))
            return false
        }

        started.set(true)
        sendText(
            sendMutex,
            FakeAgentWire.started(FakeAgentWire.requestId(request)),
        )

        for (event in script.runningEvents) {
            if (!sendEvent(event, sendMutex)) return false
        }
        return true
    }

    private suspend fun DefaultWebSocketServerSession.sendEvent(
        event: AgentEvent,
        sendMutex: Mutex,
    ): Boolean =
        when (event) {
            is AgentEvent.Log -> {
                sendBinary(sendMutex, FakeAgentWire.log(event.message))
                true
            }

            is AgentEvent.Binary -> {
                sendBinary(sendMutex, FakeAgentWire.binary(event.channel, event.payload))
                true
            }

            is AgentEvent.Error -> {
                sendText(sendMutex, FakeAgentWire.error(event.message))
                true
            }

            is AgentEvent.Exit -> {
                sendText(sendMutex, FakeAgentWire.exit(event.character, event.code))
                true
            }

            is AgentEvent.Stopped -> {
                sendText(
                    sendMutex,
                    FakeAgentWire.stopped(event.requestId, event.lichDb3Base64),
                )
                true
            }

            is AgentEvent.LogFile -> {
                sendText(
                    sendMutex,
                    FakeAgentWire.logFile(event.character, event.path, event.dataB64),
                )
                true
            }

            AgentEvent.Close -> {
                closeScripted()
                false
            }
        }

    private suspend fun DefaultWebSocketServerSession.sendText(
        sendMutex: Mutex,
        text: String,
    ) {
        sendMutex.withLock {
            send(Frame.Text(text))
        }
    }

    private suspend fun DefaultWebSocketServerSession.sendBinary(
        sendMutex: Mutex,
        bytes: ByteArray,
    ) {
        sendMutex.withLock {
            send(Frame.Binary(fin = true, data = bytes))
        }
    }

    private suspend fun DefaultWebSocketServerSession.closeScripted() {
        try {
            close(CloseReason(CloseReason.Codes.NORMAL, "Scripted disconnect"))
        } catch (_: Exception) {
            // The peer may already be gone.
        }
    }

    override fun close() {
        script.startupGate?.cancel()
        server.stop(gracePeriodMillis = 0, timeoutMillis = 1_000)
        received.close()
    }

    companion object {
        const val DEFAULT_TOKEN: String = "fake-agent-token"
        private const val AWAIT_TIMEOUT_MILLIS = 5_000L
    }
}

internal suspend fun <T> withFakeLichVmAgent(
    script: AgentScript = AgentScript(),
    token: String = FakeLichVmAgent.DEFAULT_TOKEN,
    block: suspend (FakeLichVmAgent) -> T,
): T {
    val agent = FakeLichVmAgent(script, token)
    return try {
        agent.start()
        block(agent)
    } finally {
        agent.close()
    }
}
