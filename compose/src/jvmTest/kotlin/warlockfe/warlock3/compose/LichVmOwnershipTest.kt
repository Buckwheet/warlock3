package warlockfe.warlock3.compose

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withTimeout
import warlockfe.warlock3.compose.model.GameScreen
import warlockfe.warlock3.compose.model.GameState
import warlockfe.warlock3.core.client.WarlockClient
import warlockfe.warlock3.core.client.WarlockSocket
import warlockfe.warlock3.core.lichvm.LichVmApi
import warlockfe.warlock3.core.lichvm.LichVmUploadPreparer
import warlockfe.warlock3.core.lichvm.LichVmUploads
import warlockfe.warlock3.core.prefs.LichVmSettings
import warlockfe.warlock3.core.sge.ConnectionProxySettings
import warlockfe.warlock3.core.sge.SgeSettings
import warlockfe.warlock3.core.sge.StoredConnection
import java.net.InetAddress
import java.net.ServerSocket
import java.net.SocketException
import java.nio.file.Files
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

@OptIn(ExperimentalCoroutinesApi::class)
class LichVmOwnershipTest {
    private lateinit var dir: java.nio.file.Path

    @BeforeTest
    fun setUp() {
        dir = Files.createTempDirectory("lichvm-ownership-test")
    }

    @AfterTest
    fun tearDown() {
        Dispatchers.resetMain()
        deleteTestDir(dir)
    }

    private fun connection() =
        StoredConnection(
            id = "gs3:test",
            name = "Test",
            username = "acct",
            password = "pw",
            character = "TestCharacter",
            code = "GS3",
            proxySettings = ConnectionProxySettings.NONE,
            lichVm = true,
        )

    private fun settings() = SgeSettings(host = "127.0.0.1", port = 1, certificate = ByteArray(0), secure = false)

    private fun lichVmSettings() = LichVmSettings(baseUrl = "https://lich.example.com", controlToken = "test-control-token")

    private class RecordingApi : LichVmSessionApi {
        val created = mutableListOf<String>()
        val deleted = mutableListOf<String>()
        private var counter = 0

        override suspend fun createSession(settings: LichVmSettings): LichVmSession {
            val id = "session-${++counter}"
            created += id
            return LichVmSession(id, "wss://example.invalid/session", "token-$counter") {
                deleted += id
            }
        }
    }

    private class HangingSocket : WarlockSocket {
        override var isClosed: Boolean = false
            private set

        override suspend fun connect(
            host: String,
            port: Int,
        ) = Unit

        override suspend fun readLine(): String? = awaitCancellation()

        override suspend fun readAvailable(min: Int): String? = awaitCancellation()

        override fun ready(): Boolean = false

        override suspend fun write(text: String) = Unit

        override fun close() {
            isClosed = true
        }
    }

    private class TransportAgent(
        private val hangingSocket: HangingSocket = HangingSocket(),
    ) : LichVmAgent,
        LichVmAgentTransport {
        override val socket: WarlockSocket get() = hangingSocket
        var closed = false

        override suspend fun connect(session: LichVmSession) = Unit

        override suspend fun start(
            character: LichVmCharacter,
            uploads: LichVmUploads,
        ) = Unit

        override suspend fun awaitStarted() = Unit

        override suspend fun close() {
            closed = true
        }

        override fun attachDebugOutput(client: WarlockClient) = Unit

        fun socketClosed() = hangingSocket.isClosed
    }

    @Test
    fun cancellationAtPublicationCommitsOwnership() =
        runTest {
            Dispatchers.setMain(StandardTestDispatcher(testScheduler))
            val container = testAppContainer(dir, StandardTestDispatcher(testScheduler))
            val gameState = GameState(startupConnection = null)
            val api = RecordingApi()
            val agent = TransportAgent()
            val realStarter = container.gameViewModelFactory.starter(gameState)
            var cancelledAtPublication = false
            val starter =
                GameStarter { connection ->
                    val started = realStarter.start(connection)
                    if (started) {
                        cancelledAtPublication = true
                        currentCoroutineContext().job.cancel()
                    }
                    started
                }
            val lichVm =
                LichVmConnectUseCase(
                    api = api,
                    settingsProvider = { lichVmSettings() },
                    uploadPreparer = LichVmUploadPreparer.NONE,
                    authenticate = { _, _, _ -> listOf("GAME=GS3", "KEY=fake-key") },
                    createAgent = { agent },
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

            val attempt = async { lichVm(settings(), connection(), "pw", starter) }
            advanceUntilIdle()
            attempt.join()

            assertTrue(cancelledAtPublication)
            assertTrue(attempt.isCancelled)
            val game = assertIs<GameScreen.ConnectedGameState>(gameState.screen).viewModel
            assertTrue(api.deleted.isEmpty(), "a published game's session must not be deleted")
            assertFalse(agent.closed)
            assertFalse(agent.socketClosed())
            game.close()
            advanceUntilIdle()
        }

    @Test
    fun cancellationBeforePublicationRefusesTheGameAndCleansUpTheSession() =
        runTest {
            Dispatchers.setMain(StandardTestDispatcher(testScheduler))
            val container = testAppContainer(dir, StandardTestDispatcher(testScheduler))
            val gameState = GameState(startupConnection = null)
            val api = RecordingApi()
            val agent = TransportAgent()
            val realStarter = container.gameViewModelFactory.starter(gameState)
            val wrappedStarter =
                GameStarter { connection ->
                    // The connecting job is already cancelled when the real starter commits the
                    // screen: it must refuse publication and let the attempt delete the session.
                    currentCoroutineContext().job.cancel()
                    realStarter.start(connection)
                }
            val lichVm =
                LichVmConnectUseCase(
                    api = api,
                    settingsProvider = { lichVmSettings() },
                    uploadPreparer = LichVmUploadPreparer.NONE,
                    authenticate = { _, _, _ -> listOf("GAME=GS3", "KEY=fake-key") },
                    createAgent = { agent },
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

            val attempt = async { lichVm(settings(), connection(), "pw", wrappedStarter) }
            advanceUntilIdle()
            attempt.join()

            assertTrue(attempt.isCancelled)
            assertEquals(GameScreen.Dashboard, gameState.screen)
            assertEquals(listOf("session-1"), api.deleted)
            assertTrue(agent.closed)
            assertTrue(agent.socketClosed())
        }

    @Test
    fun starterRefusalOnClosingTabCleansUpSessionAndAgent() =
        runTest {
            Dispatchers.setMain(StandardTestDispatcher(testScheduler))
            val container = testAppContainer(dir, StandardTestDispatcher(testScheduler))
            val gameState = GameState(startupConnection = null)
            gameState.beginClose()
            val api = RecordingApi()
            val agent = TransportAgent()
            val lichVm =
                LichVmConnectUseCase(
                    api = api,
                    settingsProvider = { lichVmSettings() },
                    uploadPreparer = LichVmUploadPreparer.NONE,
                    authenticate = { _, _, _ -> listOf("GAME=GS3", "KEY=fake-key") },
                    createAgent = { agent },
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
                lichVm(settings(), connection(), "pw", container.gameViewModelFactory.starter(gameState))

            assertIs<GameConnectResult.Failure>(result)
            assertEquals(listOf("session-1"), api.deleted)
            assertTrue(agent.closed)
            assertTrue(agent.socketClosed())
            assertEquals(GameScreen.Dashboard, gameState.screen)
        }

    @Test
    fun sessionDeletionUsesTheControlPlaneThatCreatedIt() =
        runBlocking {
            val server = FakeControlPlane()
            val httpClient = newLichVmHttpClient(Dispatchers.IO)
            try {
                var token = "control-original"
                var baseUrl = "http://127.0.0.1:${server.port}"
                val adapter =
                    LichVmSessionApiAdapter(
                        apiForBaseUrl = { url -> LichVmApi(httpClient, url) },
                    )
                val entered = CompletableDeferred<Unit>()
                val agent =
                    object : LichVmAgent {
                        override suspend fun connect(session: LichVmSession) {
                            entered.complete(Unit)
                            awaitCancellation()
                        }

                        override suspend fun start(
                            character: LichVmCharacter,
                            uploads: LichVmUploads,
                        ) = Unit

                        override suspend fun awaitStarted() = Unit

                        override suspend fun close() = Unit
                    }
                val attempt =
                    LichVmConnectionAttempt<Unit>(
                        api = adapter,
                        settings = LichVmSettings(baseUrl = baseUrl, controlToken = token),
                        login = { listOf("GAME=GS3", "KEY=fake-key") },
                        createAgent = { agent },
                        createClient = { error("should not create a game") },
                    )
                val job =
                    launch(Dispatchers.Default) {
                        attempt.connect(character = "TestCharacter", gameCode = "GS3", onStatus = {})
                    }
                entered.await()

                // Settings change while the session is being started.
                token = "control-changed"
                baseUrl = "http://127.0.0.1:${server.port}/wrong-control-plane"

                job.cancelAndJoin()

                withTimeout(5.seconds) {
                    while (server.deleteRequests.isEmpty()) delay(10)
                }
                val delete = server.deleteRequests.single()
                assertEquals("/v1/sessions/session-original", delete.path)
                assertEquals("Bearer control-original", delete.authorization)
                assertTrue(
                    server.requestPaths.none { it.startsWith("/wrong-control-plane") },
                    "cleanup must not follow changed settings: ${server.requestPaths}",
                )
            } finally {
                httpClient.close()
                server.close()
            }
        }

    private class FakeControlPlane {
        private val server = ServerSocket(0, 10, InetAddress.getByName("127.0.0.1"))
        val port: Int = server.localPort
        val requestPaths = CopyOnWriteArrayList<String>()
        val deleteRequests = CopyOnWriteArrayList<RecordedRequest>()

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
                        val method = requestLine.substringBefore(' ')
                        val path = requestLine.split(' ').getOrNull(1).orEmpty()
                        requestPaths += path
                        if (method == "DELETE") {
                            deleteRequests += RecordedRequest(path, authorization)
                        }
                        val (status, body) =
                            when {
                                method == "POST" && path == "/v1/sessions" -> {
                                    "201 Created" to CREATE_JSON
                                }

                                method == "DELETE" && path == "/v1/sessions/session-original" -> {
                                    "200 OK" to """{"status":"destroyed","session_id":"session-original"}"""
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

    private class RecordedRequest(
        val path: String,
        val authorization: String?,
    )

    private companion object {
        const val SESSION_TOKEN = "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef"
        val CREATE_JSON =
            """{"session_id":"session-original","token":"$SESSION_TOKEN","ws_url":"wss://example.invalid/ws","machine_id":"machine-1","region":"iad","created_at":"2026-01-01T12:00:00Z"}"""
    }
}
