package warlockfe.warlock3.compose

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withTimeout
import warlockfe.warlock3.compose.model.GameScreen
import warlockfe.warlock3.compose.model.GameState
import warlockfe.warlock3.core.client.WarlockProxy
import warlockfe.warlock3.core.sge.ConnectionProtocol
import warlockfe.warlock3.core.sge.ConnectionProxySettings
import warlockfe.warlock3.core.sge.SgeSettings
import warlockfe.warlock3.core.sge.SimuGameCredentials
import warlockfe.warlock3.core.sge.StoredConnection
import java.net.ServerSocket
import java.nio.file.Files
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

/**
 * The connect use cases dial and hand what they dialed to a [GameStarter]; they know nothing of
 * screens. Putting the game on screen, and reporting a reconnect that fails, is the game view model
 * factory's.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class GameConnectionTest {
    private lateinit var dir: java.nio.file.Path

    @BeforeTest
    fun setUp() {
        dir = Files.createTempDirectory("game-connection-test")
    }

    @AfterTest
    fun tearDown() {
        Dispatchers.resetMain()
        // The database stays open: a game's window registry queries it from flows that closing the
        // registry cancels but doesn't wait for, and a query still running when the database closes
        // crashes the JVM in native SQLite. Its files can go with it; the open handles don't mind.
        deleteTestDir(dir)
    }

    /** Records what it is handed, and closes it: nothing here needs the game to run. */
    private class RecordingStarter : GameStarter {
        val started = mutableListOf<GameConnection>()

        override suspend fun start(connection: GameConnection): Boolean {
            started += connection
            connection.client.close()
            connection.windowRegistry.close()
            return true
        }
    }

    @Test
    fun aGameServerIsDialedAndHandedToTheStarterAndSoIsItsReconnect() =
        runBlocking {
            val appContainer = testAppContainer(dir, Dispatchers.IO)
            ServerSocket(0).use { server ->
                val credentials = SimuGameCredentials(host = "127.0.0.1", port = server.localPort, key = "KEY")
                val starter = RecordingStarter()

                val result = appContainer.connectToGameUseCase(credentials, ConnectionProxySettings.NONE, starter)

                assertEquals(GameConnectResult.Started, result)
                val connection = starter.started.single()
                assertEquals("KEY", connection.key)
                // A reconnect dials the same server with the same key, and starts it the same way.
                assertEquals(GameConnectResult.Started, assertNotNull(connection.reconnect).invoke())
                assertEquals(listOf("KEY", "KEY"), starter.started.map { it.key })
            }
        }

    @Test
    fun aServerThatRefusesIsAFailureAndNothingIsStarted() =
        runBlocking {
            val appContainer = testAppContainer(dir, Dispatchers.IO)
            val closedPort = ServerSocket(0).use { it.localPort }
            val starter = RecordingStarter()

            val game =
                appContainer.connectToGameUseCase(
                    SimuGameCredentials(host = "127.0.0.1", port = closedPort, key = "KEY"),
                    ConnectionProxySettings.NONE,
                    starter,
                )
            val telnet =
                appContainer.connectToTelnetUseCase(
                    StoredConnection(
                        id = "mud",
                        name = "Mud",
                        username = "",
                        password = null,
                        character = "",
                        code = "",
                        proxySettings = ConnectionProxySettings.NONE,
                        protocol = ConnectionProtocol.TELNET,
                        host = "127.0.0.1",
                        port = closedPort,
                    ),
                    starter,
                )

            assertIs<GameConnectResult.Failure>(game)
            assertIs<GameConnectResult.Failure>(telnet)
            assertTrue(starter.started.isEmpty())
        }

    /** A proxy that is alive until closed, and launches nothing. */
    private class FakeProxy : WarlockProxy {
        @Volatile
        var closed = false

        override val isAlive: Boolean get() = !closed
        override val stdOut: Flow<String> = emptyFlow()
        override val stdErr: Flow<String> = emptyFlow()

        override fun close() {
            closed = true
        }
    }

    /** Hands out [FakeProxy]s, remembering each, and whether every earlier one was closed first. */
    private class FakeProxyFactory : WarlockProxy.Factory {
        val proxies = CopyOnWriteArrayList<FakeProxy>()
        val launchedAfterEarlierClosed = CopyOnWriteArrayList<Boolean>()

        override fun create(argv: List<String>): WarlockProxy {
            launchedAfterEarlierClosed += proxies.all { it.closed }
            return FakeProxy().also { proxies += it }
        }
    }

    private fun proxyTo(port: Int) =
        ConnectionProxySettings(enabled = true, launchCommand = "proxy", host = "127.0.0.1", port = port.toString())

    @Test
    fun aProxyStillStartingUpIsTriedAgainAndAReconnectShutsTheOldOneFirst() =
        runBlocking {
            val proxyFactory = FakeProxyFactory()
            val appContainer = testAppContainer(dir, Dispatchers.IO, proxyFactory)
            val port = ServerSocket(0).use { it.localPort }
            val started = CopyOnWriteArrayList<GameConnection>()
            // Keeps what it is handed open, as a game on screen would.
            val starter =
                GameStarter {
                    started += it
                    true
                }
            // The proxy starts listening a while after it is launched.
            val server =
                async(Dispatchers.IO) {
                    delay(1500)
                    ServerSocket(port)
                }
            try {
                val credentials = SimuGameCredentials(host = "game.example", port = 1, key = "KEY")
                val result = appContainer.connectToGameUseCase(credentials, proxyTo(port), starter)

                assertEquals(GameConnectResult.Started, result)
                val proxy = proxyFactory.proxies.single()
                // The game's client owns the proxy now.
                assertTrue(!proxy.closed)

                assertEquals(GameConnectResult.Started, assertNotNull(started.single().reconnect).invoke())
                assertEquals(listOf(true, true), proxyFactory.launchedAfterEarlierClosed)
                assertTrue(proxy.closed)
            } finally {
                started.forEach {
                    it.client.close()
                    it.windowRegistry.close()
                }
                server.await().close()
            }
        }

    @Test
    fun givingUpOnAProxyThatNeverListensShutsItDown() =
        runBlocking {
            val proxyFactory = FakeProxyFactory()
            val appContainer = testAppContainer(dir, Dispatchers.IO, proxyFactory)
            val closedPort = ServerSocket(0).use { it.localPort }
            val starter = RecordingStarter()

            val connect =
                launch(Dispatchers.IO) {
                    appContainer.connectToGameUseCase(
                        SimuGameCredentials(host = "game.example", port = 1, key = "KEY"),
                        proxyTo(closedPort),
                        starter,
                    )
                }
            withTimeout(10.seconds) { while (proxyFactory.proxies.isEmpty()) delay(20) }
            delay(1200)
            connect.cancelAndJoin()

            assertTrue(proxyFactory.proxies.single().closed, "the proxy outlived the connect")
            assertTrue(starter.started.isEmpty())
        }

    @Test
    fun aProxyHandoffReportsOutcomesRetriesAndIgnoresDirectConnections() =
        runBlocking {
            val creds = SimuGameCredentials(host = "game.example", port = 1, key = "KEY")
            val handoffs = CopyOnWriteArrayList<Triple<Double, Int, Boolean>>()
            var proxyFactory = WarlockProxy.Factory { throw UnsupportedOperationException() }
            val container = testAppContainer(dir, Dispatchers.IO, { proxyFactory.create(it) }) { a, b, c, _ -> handoffs += Triple(a, b, c) }

            suspend fun dial(
                p: Int,
                launch: String? = null,
                host: String = "game.example",
                s: GameStarter = RecordingStarter(),
            ) = container.connectToGameUseCase(creds.copy(host = host, port = p), proxyTo(p).copy(launchCommand = launch), s)
            try {
                ServerSocket(0).use { s ->
                    assertEquals(GameConnectResult.Started, dial(s.localPort))
                    var calls = 0
                    val refused =
                        dial(s.localPort) { g ->
                            calls++
                            g.client.close()
                            g.windowRegistry.close()
                            false
                        }
                    assertIs<GameConnectResult.Failure>(refused)
                    assertEquals(1, calls)
                }
                val closed = ServerSocket(0).use { it.localPort }
                assertIs<GameConnectResult.Failure>(dial(closed))
                val direct = creds.copy(host = "127.0.0.1", port = closed)
                assertIs<GameConnectResult.Failure>(
                    container.connectToGameUseCase(direct, ConnectionProxySettings.NONE, RecordingStarter()),
                )
                assertFailsWith<IllegalArgumentException> { dial(1, "proxy", host = "bad host") }
                proxyFactory = FakeProxyFactory()
                val port = ServerSocket(0).use { it.localPort }
                val s = async(Dispatchers.IO) { delay(300).let { ServerSocket(port) } }
                try {
                    assertEquals(GameConnectResult.Started, dial(port, "proxy"))
                } finally {
                    s.await().close()
                }
                proxyFactory = WarlockProxy.Factory { error("missing") }
                assertFailsWith<IllegalStateException> { dial(1, "proxy") }
            } finally {
                container.close()
            }
            assertEquals(listOf(true, false, false, false, true, false), handoffs.map { it.third })
            assertTrue(handoffs.all { it.first >= 0.0 } && handoffs.take(4).all { it.second == 0 })
            assertTrue(handoffs[4].second >= 1 && handoffs[5].second == 0)
        }

    @Test
    fun aGameThatFailsToStartIsNotADialFailureAndIsNotRetried() =
        runBlocking {
            val proxyFactory = FakeProxyFactory()
            val appContainer = testAppContainer(dir, Dispatchers.IO, proxyFactory)
            ServerSocket(0).use { server ->
                var attempts = 0
                val starter =
                    GameStarter { connection ->
                        attempts++
                        // The starter owns what it was handed, failing or not.
                        connection.client.close()
                        connection.windowRegistry.close()
                        throw IllegalStateException("no window for it")
                    }

                val result =
                    appContainer.connectToGameUseCase(
                        SimuGameCredentials(host = "game.example", port = 1, key = "KEY"),
                        proxyTo(server.localPort),
                        starter,
                    )

                val message = assertIs<GameConnectResult.Failure>(result).message
                assertTrue("didn't start" in message && "no window for it" in message, message)
                assertEquals(1, attempts)
                assertTrue(proxyFactory.proxies.single().closed)
            }
        }

    @Test
    fun aReconnectThatFailsPutsItsReasonOnScreen() =
        runTest {
            Dispatchers.setMain(StandardTestDispatcher(testScheduler))
            val appContainer = testAppContainer(dir, StandardTestDispatcher(testScheduler))
            val gameState = GameState(startupConnection = null)

            failReconnect(appContainer, appContainer.gameViewModelFactory.starter(gameState), gameState)

            val error = assertIs<GameScreen.ErrorState>(gameState.screen)
            assertEquals("The server is gone.", error.message)
            assertEquals(GameScreen.Dashboard, error.returnTo)
        }

    @Test
    fun aWizardGameWhoseReconnectFailsGoesBackToTheWizard() =
        runTest {
            Dispatchers.setMain(StandardTestDispatcher(testScheduler))
            val appContainer = testAppContainer(dir, StandardTestDispatcher(testScheduler))
            val gameState = GameState(startupConnection = null)
            val sgeSettings = SgeSettings(host = "127.0.0.1", port = 1, certificate = ByteArray(0), secure = false)
            val starter = MainScreenViewModels(appContainer, sgeSettings).wizardStarter(gameState)

            failReconnect(appContainer, starter, gameState)

            assertEquals(GameScreen.NewGameState, assertIs<GameScreen.ErrorState>(gameState.screen).returnTo)
        }

    /** Starts a replayed game through [starter] whose reconnect fails, and presses Reconnect. */
    private suspend fun TestScope.failReconnect(
        appContainer: AppContainer,
        starter: GameStarter,
        gameState: GameState,
    ) {
        val windowRegistry = appContainer.windowRegistryFactory.create()
        val client =
            appContainer.warlockClientFactory.createClient(
                windowRegistry = windowRegistry,
                socket = ReplaySocket(listOf("Welcome back.")),
            )
        starter.start(
            GameConnection(
                client = client,
                windowRegistry = windowRegistry,
                key = "",
                reconnect = { GameConnectResult.Failure("The server is gone.") },
            ),
        )
        advanceUntilIdle()
        assertIs<GameScreen.ConnectedGameState>(gameState.screen).viewModel.reconnect()
        advanceUntilIdle()
    }

    private suspend fun kotlinx.coroutines.CoroutineScope.launchProxy(
        settings: ConnectionProxySettings,
        count: Int = 1,
    ): List<List<String>> {
        val launched = CopyOnWriteArrayList<List<String>>()
        val listeners = CopyOnWriteArrayList<ServerSocket>()
        val factory =
            WarlockProxy.Factory { argv ->
                launched += argv
                val port = argv.single { it.startsWith("--listen=") || it.startsWith("--detachable-client=") }.substringAfter('=').toInt()
                listeners += ServerSocket(port)
                FakeProxy()
            }
        val container = testAppContainer(dir, Dispatchers.IO, factory)
        val starter =
            GameStarter { connection ->
                if (count > 1 && launched.size == 1) withTimeout(5.seconds) { while (launched.size < 2) delay(5) }
                connection.client.close().also { connection.windowRegistry.close() }
                true
            }
        try {
            val creds = SimuGameCredentials("game.example", 1, "KEY")
            val connect = suspend { container.connectToGameUseCase(creds, settings, starter) }
            val results = List(count) { async(Dispatchers.IO) { connect() } }
            results.forEach { assertEquals(GameConnectResult.Started, withTimeout(10.seconds) { it.await() }) }
            return launched.toList()
        } finally {
            listeners.forEach { it.close() }
            container.close()
        }
    }

    @Test
    fun ephemeralProxyPortsAndUpstreamGamePortsArePreservedForEachTrigger() =
        runBlocking {
            val listen = launchProxy(ConnectionProxySettings(true, "proxy --listen={port} --upstream {host}:{port}", "127.0.0.1", "0"), 2)
            assertEquals(2, listen.map { it.single { a -> a.startsWith("--listen=") }.substringAfter('=') }.toSet().size)
            assertTrue(listen.all { "game.example:1" in it })
            val lich = launchProxy(ConnectionProxySettings(true, "lich -g {host}:{port}", null, null)).single()
            assertTrue("game.example:1" in lich && lich.any { it.startsWith("--detachable-client=") })
            val explicitSettings = ConnectionProxySettings(true, "lich -g {host}:{port} --detachable-client={port}", null, null)
            val explicit = launchProxy(explicitSettings).single()
            assertTrue("game.example:1" in explicit && explicit.single { it.startsWith("--detachable-client=") } != "--detachable-client=1")
        }

    @Test
    fun aQueuedProxyLaunchReportsGateWaitSeparatelyFromDialTime() =
        runBlocking {
            val handoffs = CopyOnWriteArrayList<Pair<Double, Double>>()
            val proxyFactory = FakeProxyFactory()
            val container = testAppContainer(dir, Dispatchers.IO, proxyFactory) { d, _, _, g -> handoffs.add(d to g) }
            val server = ServerSocket(0)
            val release = CompletableDeferred<Unit>()
            val started = CopyOnWriteArrayList<GameConnection>()
            val starter =
                GameStarter { connection ->
                    started += connection
                    if (started.size == 1) release.await()
                    true
                }
            try {
                val creds = SimuGameCredentials("game.example", 1, "KEY")
                val settings = proxyTo(server.localPort)
                val connect = suspend { container.connectToGameUseCase(creds, settings, starter) }
                val first = async(Dispatchers.IO) { connect() }
                withTimeout(5.seconds) { while (started.isEmpty()) delay(5) }
                val second = async(Dispatchers.IO, start = CoroutineStart.UNDISPATCHED) { connect() }
                delay(500)
                release.complete(Unit)
                assertEquals(GameConnectResult.Started, first.await())
                assertEquals(GameConnectResult.Started, second.await())
                assertTrue(handoffs[0].second < 200.0, "first launch did not wait: ${handoffs[0]}")
                assertTrue(handoffs[1].second >= 400.0, "second launch did not report its gate wait: ${handoffs[1]}")
                assertTrue(handoffs[1].first < handoffs[1].second, "duration should exclude gate wait: ${handoffs[1]}")
            } finally {
                started.forEach { c -> c.client.close().also { c.windowRegistry.close() } }
                server.close()
                container.close()
            }
        }
}
