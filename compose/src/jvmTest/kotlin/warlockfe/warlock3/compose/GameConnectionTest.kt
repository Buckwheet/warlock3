package warlockfe.warlock3.compose

import kotlinx.coroutines.CompletableDeferred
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
import java.net.InetAddress
import java.net.ServerSocket
import java.nio.file.Files
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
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

    private data class ProxyHandoff(
        val durationMs: Double,
        val gateWaitMs: Double,
        val retryCount: Int,
        val success: Boolean,
    )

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
            val handoffs = CopyOnWriteArrayList<ProxyHandoff>()
            var proxyFactory = WarlockProxy.Factory { throw UnsupportedOperationException() }
            val container =
                testAppContainer(dir, Dispatchers.IO, { proxyFactory.create(it) }) { d, g, r, ok ->
                    handoffs += ProxyHandoff(d, g, r, ok)
                }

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
            assertEquals(listOf(true, false, false, false, true, false), handoffs.map { it.success })
            assertTrue(handoffs.all { it.durationMs >= 0.0 && it.gateWaitMs >= 0.0 })
            assertTrue(handoffs.take(4).all { it.retryCount == 0 })
            assertTrue(handoffs[4].retryCount >= 1 && handoffs[5].retryCount == 0)
        }

    @Test
    fun aProxyLaunchWaitingForTheGateReportsGateWaitSeparatelyFromDialTime() =
        runBlocking {
            val proxyFactory = FakeProxyFactory()
            val handoffs = CopyOnWriteArrayList<ProxyHandoff>()
            val container =
                testAppContainer(dir, Dispatchers.IO, proxyFactory) { d, g, r, ok ->
                    handoffs += ProxyHandoff(d, g, r, ok)
                }
            val creds = SimuGameCredentials(host = "game.example", port = 1, key = "KEY")
            val port = ServerSocket(0).use { it.localPort }
            val started = CopyOnWriteArrayList<GameConnection>()
            val starter =
                GameStarter {
                    started += it
                    true
                }
            val server = async(Dispatchers.IO) { delay(600).let { ServerSocket(port) } }
            try {
                val first = async(Dispatchers.IO) { container.connectToGameUseCase(creds, proxyTo(port), starter) }
                withTimeout(5.seconds) { while (proxyFactory.proxies.isEmpty()) delay(10) }
                val second = async(Dispatchers.IO) { container.connectToGameUseCase(creds, proxyTo(port), starter) }
                assertEquals(GameConnectResult.Started, first.await())
                assertEquals(GameConnectResult.Started, second.await())
                assertEquals(2, handoffs.size)
                assertTrue(handoffs[0].gateWaitMs < 250.0, "first launch did not wait: ${handoffs[0]}")
                assertTrue(handoffs[1].gateWaitMs >= 400.0, "second launch did not report its gate wait: ${handoffs[1]}")
                assertTrue(
                    handoffs[1].durationMs < handoffs[1].gateWaitMs,
                    "duration should measure dial/startup, not lock wait: ${handoffs[1]}",
                )
            } finally {
                started.forEach {
                    it.client.close()
                    it.windowRegistry.close()
                }
                server.await().close()
                container.close()
            }
        }

    @Test
    fun concurrentProxyLaunchesWithEphemeralPortsRunInParallel() =
        runBlocking {
            val created = AtomicInteger(0)
            val secondCreated = CompletableDeferred<Unit>()
            val launched = CopyOnWriteArrayList<List<String>>()
            val listeners = CopyOnWriteArrayList<ServerSocket>()
            val proxyFactory =
                WarlockProxy.Factory { argv ->
                    launched += argv
                    val port = argv.single { it.startsWith("--listen=") }.substringAfter("--listen=").toInt()
                    listeners += ServerSocket(port, 10, InetAddress.getByName("127.0.0.1"))
                    if (created.incrementAndGet() == 2) secondCreated.complete(Unit)
                    FakeProxy()
                }
            val container = testAppContainer(dir, Dispatchers.IO, proxyFactory)
            val started = CopyOnWriteArrayList<GameConnection>()
            val starters = AtomicInteger(0)
            val starter =
                GameStarter { connection ->
                    started += connection
                    if (starters.incrementAndGet() == 1) withTimeout(5.seconds) { secondCreated.await() }
                    true
                }
            val creds = SimuGameCredentials(host = "game.example", port = 1, key = "KEY")
            val settings =
                ConnectionProxySettings(
                    enabled = true,
                    launchCommand = "proxy --listen={localPort}",
                    host = "127.0.0.1",
                    port = "0",
                )
            try {
                val first = async(Dispatchers.IO) { container.connectToGameUseCase(creds, settings, starter) }
                val second = async(Dispatchers.IO) { container.connectToGameUseCase(creds, settings, starter) }
                assertEquals(GameConnectResult.Started, withTimeout(10.seconds) { first.await() })
                assertEquals(GameConnectResult.Started, withTimeout(10.seconds) { second.await() })
                val ports =
                    launched.map { argv ->
                        argv.single { it.startsWith("--listen=") }.substringAfter("--listen=").toInt()
                    }
                assertEquals(2, ports.size)
                assertEquals(2, ports.toSet().size, "each ephemeral launch must get its own port: $ports")
            } finally {
                started.forEach {
                    it.client.close()
                    it.windowRegistry.close()
                }
                listeners.forEach { it.close() }
                container.close()
            }
        }

    @Test
    fun aLichLaunchUsingTheGamePortPlaceholderGetsItsOwnEphemeralLocalPort() =
        runBlocking {
            val launched = CopyOnWriteArrayList<List<String>>()
            val listeners = CopyOnWriteArrayList<ServerSocket>()
            val proxyFactory =
                WarlockProxy.Factory { argv ->
                    launched += argv
                    val port = argv.single { it.startsWith("--detachable-client=") }.substringAfter("=").toInt()
                    listeners += ServerSocket(port, 10, InetAddress.getByName("127.0.0.1"))
                    FakeProxy()
                }
            val container = testAppContainer(dir, Dispatchers.IO, proxyFactory)
            val started = CopyOnWriteArrayList<GameConnection>()
            val creds = SimuGameCredentials(host = "game.example", port = 1, key = "KEY")
            val settings =
                ConnectionProxySettings(
                    enabled = true,
                    launchCommand = "ruby lich.rbw -g {host}:{port}",
                    host = null,
                    port = null,
                )
            try {
                val result =
                    withTimeout(10.seconds) {
                        container.connectToGameUseCase(
                            creds,
                            settings,
                            GameStarter {
                                started += it
                                true
                            },
                        )
                    }
                assertEquals(GameConnectResult.Started, result)
                val argv = launched.single()
                assertTrue("game.example:1" in argv, "the game server port must stay untouched: $argv")
                val port = argv.single { it.startsWith("--detachable-client=") }.substringAfter("=").toInt()
                assertEquals(listeners.single().localPort, port)
            } finally {
                started.forEach {
                    it.client.close()
                    it.windowRegistry.close()
                }
                listeners.forEach { it.close() }
                container.close()
            }
        }

    @Test
    fun aLichLaunchWithAnExplicitDetachableClientFlagDialsThatListener() =
        runBlocking {
            val launched = CopyOnWriteArrayList<List<String>>()
            val listeners = CopyOnWriteArrayList<ServerSocket>()
            val proxyFactory =
                WarlockProxy.Factory { argv ->
                    launched += argv
                    val port =
                        argv
                            .single { it.startsWith("--detachable-client=") }
                            .substringAfter("=")
                            .toInt()
                    listeners += ServerSocket(port, 10, InetAddress.getByName("127.0.0.1"))
                    FakeProxy()
                }
            val container = testAppContainer(dir, Dispatchers.IO, proxyFactory)
            val started = CopyOnWriteArrayList<GameConnection>()
            val gamePort = ServerSocket(0).use { it.localPort }
            val creds = SimuGameCredentials(host = "game.example", port = gamePort, key = "KEY")
            val settings =
                ConnectionProxySettings(
                    enabled = true,
                    launchCommand = "ruby lich.rbw -g {host}:{port} --detachable-client={port}",
                    host = "127.0.0.1",
                    port = null,
                )
            try {
                val result =
                    withTimeout(10.seconds) {
                        container.connectToGameUseCase(
                            creds,
                            settings,
                            GameStarter {
                                started += it
                                true
                            },
                        )
                    }
                assertEquals(GameConnectResult.Started, result)
                val argv = launched.single()
                assertTrue("game.example:$gamePort" in argv, "the game server port must stay untouched: $argv")
                val listenerPort = listeners.single().localPort
                assertEquals(gamePort, listenerPort)
                assertEquals(
                    listOf("--detachable-client=$listenerPort"),
                    argv.filter { it.startsWith("--detachable-client=") },
                )
            } finally {
                started.forEach {
                    it.client.close()
                    it.windowRegistry.close()
                }
                listeners.forEach { it.close() }
                container.close()
            }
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
}
