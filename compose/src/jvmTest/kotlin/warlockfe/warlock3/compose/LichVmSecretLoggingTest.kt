package warlockfe.warlock3.compose

import co.touchlab.kermit.LogWriter
import co.touchlab.kermit.Logger
import co.touchlab.kermit.Severity
import io.ktor.server.application.install
import io.ktor.server.engine.embeddedServer
import io.ktor.server.routing.routing
import io.ktor.server.websocket.webSocket
import io.ktor.websocket.Frame
import io.ktor.websocket.readText
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import warlockfe.warlock3.compose.model.GameScreen
import warlockfe.warlock3.compose.model.GameState
import warlockfe.warlock3.core.lichvm.LichVmApi
import warlockfe.warlock3.core.lichvm.LichVmUploadPreparer
import warlockfe.warlock3.core.prefs.LichVmSettings
import warlockfe.warlock3.core.sge.ConnectionProxySettings
import warlockfe.warlock3.core.sge.SgeSettings
import warlockfe.warlock3.core.sge.StoredConnection
import java.net.InetAddress
import java.net.ServerSocket
import java.net.SocketException
import java.nio.file.Files
import java.util.Collections
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds
import io.ktor.server.cio.CIO as ServerCIO
import io.ktor.server.websocket.WebSockets as ServerWebSockets

/**
 * Drives the real Lich VM API, transport and game wiring with a recording Kermit writer: neither a
 * successful login nor a failure that echoes credentials may put a credential into application logs.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class LichVmSecretLoggingTest {
    private lateinit var dir: java.nio.file.Path

    @BeforeTest
    fun setUp() {
        dir = Files.createTempDirectory("lichvm-secret-logging-test")
    }

    @AfterTest
    fun tearDown() {
        Dispatchers.resetMain()
        deleteTestDir(dir)
    }

    private fun connection(password: String) =
        StoredConnection(
            id = "gs3:test",
            name = "Test",
            username = "acct",
            password = password,
            character = "TestCharacter",
            code = "GS3",
            proxySettings = ConnectionProxySettings.NONE,
            lichVm = true,
        )

    private fun settings() = SgeSettings(host = "127.0.0.1", port = 1, certificate = ByteArray(0), secure = false)

    private class RecordingWriter(
        private val entries: MutableList<String>,
    ) : LogWriter() {
        override fun log(
            severity: Severity,
            message: String,
            tag: String,
            throwable: Throwable?,
        ) {
            val line =
                buildString {
                    append(severity.name)
                        .append(' ')
                        .append(tag)
                        .append(": ")
                        .append(message)
                    if (throwable != null) append('\n').append(throwable.stackTraceToString())
                }
            synchronized(entries) { entries += line }
        }
    }

    private suspend fun withRecordingLogger(block: suspend (entries: MutableList<String>) -> Unit): MutableList<String> {
        val entries = Collections.synchronizedList(mutableListOf<String>())
        val previousWriters = Logger.mutableConfig.logWriterList
        val previousSeverity = Logger.mutableConfig.minSeverity
        try {
            Logger.setLogWriters(RecordingWriter(entries))
            Logger.setMinSeverity(Severity.Verbose)
            Logger.withTag("LichVmSecretLoggingTest").d { "recording started" }
            block(entries)
        } finally {
            Logger.mutableConfig.logWriterList = previousWriters
            Logger.mutableConfig.minSeverity = previousSeverity
        }
        return entries
    }

    private fun outputOf(entries: MutableList<String>): String {
        val snapshot = synchronized(entries) { entries.toList() }
        val output = snapshot.joinToString("\n")
        assertTrue(output.contains("recording started"), "the recording logger captured nothing")
        return output
    }

    private fun assertNoSecrets(
        entries: MutableList<String>,
        secrets: List<String>,
    ) {
        val output = outputOf(entries)
        for (secret in secrets) {
            assertFalse(output.contains(secret), "Sensitive test value appeared in application logs: $secret")
        }
    }

    @Test
    fun successfulConnectionLogsNoCredentials() =
        runBlocking {
            Dispatchers.setMain(Dispatchers.Unconfined)
            val controlToken = "success-control-token-sentinel-8f2a"
            val sessionToken = "1111aaaa2222bbbb3333cccc4444dddd5555eeee6666ffff7777aaaa8888bbbb"
            val sgeKey = "success-sge-key-sentinel-6k3m"
            val password = "success-playnet-password-sentinel-9p4q"
            val sessionId = "session-success"
            val startFrames = CopyOnWriteArrayList<String>()
            val server =
                embeddedServer(ServerCIO, port = 0) {
                    install(ServerWebSockets)
                    routing {
                        webSocket("/v1/ws") {
                            val rawStart = (incoming.receive() as Frame.Text).readText()
                            startFrames += rawStart
                            send(Frame.Binary(true, byteArrayOf(1) + "Starting Lich...".encodeToByteArray()))
                            send(
                                Frame.Binary(
                                    true,
                                    byteArrayOf(1) + "agent log $sessionToken KEY=$sgeKey".encodeToByteArray(),
                                ),
                            )
                            send(Frame.Binary(true, byteArrayOf(1) + rawStart.encodeToByteArray()))
                            send(Frame.Text("""{"type":"started","request_id":"${requestIdOf(rawStart)}"}"""))
                            while (isActive) {
                                val frame = incoming.receiveCatching().getOrNull() ?: break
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
                    }
                }.start(wait = false)
            val port =
                server.engine
                    .resolvedConnectors()
                    .first()
                    .port
            val control = FakeControlPlane(sessionId, sessionToken, port)
            val httpClient = newLichVmHttpClient(Dispatchers.IO)
            val container = testAppContainer(dir, Dispatchers.IO)
            val entries =
                withRecordingLogger { entries ->
                    try {
                        val gameState = GameState(startupConnection = null)
                        val api =
                            LichVmSessionApiAdapter(
                                apiForBaseUrl = { LichVmApi(httpClient, it) },
                            )
                        val agentLogs = Collections.synchronizedList(mutableListOf<String>())
                        val lichVmSettings = LichVmSettings(control.baseUrl, controlToken)
                        val lichVm =
                            LichVmConnectUseCase(
                                api = api,
                                settingsProvider = { lichVmSettings },
                                uploadPreparer = LichVmUploadPreparer.NONE,
                                authenticate = { _, _, suppliedPassword ->
                                    assertEquals(password, suppliedPassword)
                                    listOf("GAME=GS3", "KEY=$sgeKey")
                                },
                                createAgent = {
                                    LichVmSocketAgent(
                                        httpClient = { httpClient },
                                        scope = container.externalScope,
                                        onLog = { line ->
                                            agentLogs += line
                                            Logger.withTag("LichVm").d { line }
                                        },
                                    )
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

                        val result =
                            lichVm(
                                sgeSettings = settings(),
                                connection = connection(password),
                                password = password,
                                starter = container.gameViewModelFactory.starter(gameState),
                            )

                        assertEquals(GameConnectResult.Started, result)
                        assertEquals(listOf("Bearer $controlToken"), control.authorizations)
                        assertTrue(startFrames.single().contains("KEY=$sgeKey"))
                        withTimeout(5.seconds) {
                            while (agentLogs.size < 3) delay(10)
                        }
                        val output = outputOf(entries)
                        assertTrue(output.contains("Starting Lich..."))
                        assertTrue(output.contains("[REDACTED]"))

                        val game = assertIs<GameScreen.ConnectedGameState>(gameState.screen).viewModel
                        game.close()
                    } finally {
                        httpClient.close()
                        server.stop(gracePeriodMillis = 0, timeoutMillis = 1_000)
                        control.close()
                    }
                }

            assertNoSecrets(
                entries,
                listOf(controlToken, sessionToken, sgeKey, "KEY=$sgeKey", password),
            )
        }

    @Test
    fun failedConnectionLogsNoCredentials() =
        runBlocking {
            Dispatchers.setMain(Dispatchers.Unconfined)
            val controlToken = "failure-control-token-sentinel-3b7c"
            val sessionToken = "9999ffff8888eeee7777dddd6666cccc5555bbbb4444aaaa3333ffff2222eeee"
            val sgeKey = "failure-sge-key-sentinel-4j7n"
            val password = "failure-playnet-password-sentinel-2r5s"
            val sessionId = "session-failure"
            val server =
                embeddedServer(ServerCIO, port = 0) {
                    install(ServerWebSockets)
                    routing {
                        webSocket("/v1/ws") {
                            val rawStart = (incoming.receive() as Frame.Text).readText()
                            send(
                                Frame.Binary(
                                    true,
                                    byteArrayOf(1) + "failing log $sessionToken KEY=$sgeKey".encodeToByteArray(),
                                ),
                            )
                            val message =
                                "agent failure control=$controlToken session=$sessionToken " +
                                    "password=$password key=$sgeKey KEY=$sgeKey raw=$rawStart"
                            send(
                                Frame.Text(
                                    """{"type":"error","request_id":"${requestIdOf(rawStart)}","message":${JsonPrimitive(message)}}""",
                                ),
                            )
                            while (isActive) {
                                val frame = incoming.receiveCatching().getOrNull() ?: break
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
                    }
                }.start(wait = false)
            val port =
                server.engine
                    .resolvedConnectors()
                    .first()
                    .port
            val control = FakeControlPlane(sessionId, sessionToken, port)
            val httpClient = newLichVmHttpClient(Dispatchers.IO)
            val container = testAppContainer(dir, Dispatchers.IO)
            val entries =
                withRecordingLogger { entries ->
                    try {
                        val gameState = GameState(startupConnection = null)
                        val api =
                            LichVmSessionApiAdapter(
                                apiForBaseUrl = { LichVmApi(httpClient, it) },
                            )
                        val lichVmSettings = LichVmSettings(control.baseUrl, controlToken)
                        val lichVm =
                            LichVmConnectUseCase(
                                api = api,
                                settingsProvider = { lichVmSettings },
                                uploadPreparer = LichVmUploadPreparer.NONE,
                                authenticate = { _, _, suppliedPassword ->
                                    assertEquals(password, suppliedPassword)
                                    listOf("GAME=GS3", "KEY=$sgeKey")
                                },
                                createAgent = {
                                    LichVmSocketAgent(
                                        httpClient = { httpClient },
                                        scope = container.externalScope,
                                        onLog = { line -> Logger.withTag("LichVm").d { line } },
                                    )
                                },
                                createGame = { _, _, _ -> error("a failed attempt must not create a game") },
                            )

                        val result =
                            lichVm(
                                sgeSettings = settings(),
                                connection = connection(password),
                                password = password,
                                starter = container.gameViewModelFactory.starter(gameState),
                            )

                        val failure = assertIs<GameConnectResult.Failure>(result)
                        for (secret in listOf(controlToken, sessionToken, sgeKey, "KEY=$sgeKey", password)) {
                            assertFalse(failure.message.contains(secret), "failure message exposed a credential")
                        }
                        assertEquals(GameScreen.Dashboard, gameState.screen)
                        assertEquals(listOf("/v1/sessions/$sessionId"), control.deletes)
                    } finally {
                        httpClient.close()
                        server.stop(gracePeriodMillis = 0, timeoutMillis = 1_000)
                        control.close()
                    }
                }

            assertNoSecrets(
                entries,
                listOf(controlToken, sessionToken, sgeKey, "KEY=$sgeKey", password),
            )
        }

    private fun requestIdOf(rawStart: String): String =
        Json
            .parseToJsonElement(rawStart)
            .jsonObject
            .getValue("request_id")
            .jsonPrimitive.content

    private class FakeControlPlane(
        private val sessionId: String,
        private val sessionToken: String,
        wsPort: Int,
    ) {
        private val server = ServerSocket(0, 10, InetAddress.getByName("127.0.0.1"))
        val port: Int = server.localPort
        val baseUrl: String get() = "http://127.0.0.1:$port"
        val authorizations = CopyOnWriteArrayList<String>()
        val deletes = CopyOnWriteArrayList<String>()
        private val createJson =
            """{"session_id":"$sessionId","token":"$sessionToken","ws_url":"ws://127.0.0.1:$wsPort/v1/ws","machine_id":"machine-1","region":"iad","created_at":"2026-01-01T12:00:00Z"}"""

        private val thread =
            Thread {
                while (!server.isClosed) {
                    val socket =
                        try {
                            server.accept()
                        } catch (_: SocketException) {
                            break
                        }
                    socket.use { client ->
                        val reader = client.getInputStream().bufferedReader(Charsets.ISO_8859_1)
                        val requestLine = reader.readLine() ?: return@use
                        var authorization: String? = null
                        while (true) {
                            val line = reader.readLine() ?: break
                            if (line.isEmpty()) break
                            if (line.startsWith("Authorization:", ignoreCase = true)) {
                                authorization = line.substringAfter(':').trim()
                            }
                        }
                        if (authorization != null) authorizations += authorization
                        val method = requestLine.substringBefore(' ')
                        val path = requestLine.split(' ').getOrNull(1).orEmpty()
                        val (status, body) =
                            when {
                                method == "POST" && path == "/v1/sessions" -> {
                                    "201 Created" to createJson
                                }

                                method == "DELETE" && path == "/v1/sessions/$sessionId" -> {
                                    deletes += path
                                    "200 OK" to """{"status":"destroyed","session_id":"$sessionId"}"""
                                }

                                else -> {
                                    "404 Not Found" to """{"error":"not found"}"""
                                }
                            }
                        val response =
                            "HTTP/1.1 $status\r\n" +
                                "Content-Type: application/json\r\n" +
                                "Content-Length: ${body.toByteArray().size}\r\n" +
                                "Connection: close\r\n\r\n$body"
                        client.getOutputStream().let {
                            it.write(response.toByteArray(Charsets.UTF_8))
                            it.flush()
                        }
                    }
                }
            }.apply {
                isDaemon = true
                start()
            }

        fun close() {
            server.close()
            thread.join(2_000)
        }
    }
}
