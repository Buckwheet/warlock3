package warlockfe.warlock3.compose

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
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
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import warlockfe.warlock3.compose.lichvm.fixtures.FakeLichVmAgent
import warlockfe.warlock3.compose.lichvm.fixtures.withFakeLichVmAgent
import warlockfe.warlock3.compose.model.GameScreen
import warlockfe.warlock3.compose.model.GameState
import warlockfe.warlock3.core.client.ClientPromptEvent
import warlockfe.warlock3.core.client.WarlockProxy
import warlockfe.warlock3.core.lichvm.LichVmUploads
import warlockfe.warlock3.core.sge.ConnectionProtocol
import warlockfe.warlock3.core.sge.ConnectionProxySettings
import warlockfe.warlock3.core.sge.SgeEvent
import warlockfe.warlock3.core.sge.SgeSettings
import warlockfe.warlock3.core.sge.SimuGameCredentials
import warlockfe.warlock3.core.sge.StoredConnection
import warlockfe.warlock3.core.util.SharedDispatchers
import java.net.ServerSocket
import java.nio.file.Files
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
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
    fun proxyOwnershipSurvivesCancellationAtLaunchAndAfterStart() =
        runBlocking {
            val unowned = FakeProxy()
            lateinit var c1: Job
            val app1 = testAppContainer(dir, Dispatchers.IO, WarlockProxy.Factory { unowned.also { c1.cancel() } })
            c1 =
                launch(Dispatchers.IO, start = CoroutineStart.LAZY) {
                    app1.connectToGameUseCase(
                        SimuGameCredentials("g", 1, "K"),
                        proxyTo(ServerSocket(0).use { it.localPort }),
                        RecordingStarter(),
                    )
                }
            c1.start()
            withTimeout(10.seconds) { c1.join() }
            assertTrue(unowned.closed, "the proxy outlived the cancelled launch")

            val owned = FakeProxy()
            val app2 = testAppContainer(dir, Dispatchers.IO, WarlockProxy.Factory { owned })
            ServerSocket(0).use { server ->
                var started: GameConnection? = null
                lateinit var c2: Job
                c2 =
                    launch(Dispatchers.IO, start = CoroutineStart.LAZY) {
                        app2.connectToGameUseCase(
                            SimuGameCredentials("g", 1, "K"),
                            proxyTo(server.localPort),
                            GameStarter {
                                started = it
                                c2.cancel()
                                true
                            },
                        )
                    }
                c2.start()
                withTimeout(10.seconds) { c2.join() }
                checkNotNull(started).let {
                    assertTrue(!owned.closed, "the live game's proxy was closed by the cancelled connect")
                    it.client.close()
                    it.windowRegistry.close()
                    assertTrue(owned.closed, "the game's client owns and closes the proxy")
                }
            }
        }

    @Test
    fun aFullBlockingPoolDoesNotStopSgeWraythOrLichVm() =
        runBlocking {
            val container = testAppContainer(dir)
            val registry = container.windowRegistryFactory.create()
            val client =
                container.warlockClientFactory.createClient(
                    registry,
                    ReplaySocket(
                        listOf("<mode id=\"GAME\"/>", "<app game='GS4' char='Tholan'/>", "Hello", "<prompt time=\"1\">&gt;</prompt>"),
                    ),
                )
            val prompted = CompletableDeferred<Unit>()
            val collector =
                launch(Dispatchers.Unconfined) { client.eventFlow.collect { if (it is ClientPromptEvent) prompted.complete(Unit) } }
            // Two blockingIo workers are held by AppContainer's two config watchers.
            val entered = CountDownLatch(SharedDispatchers.IO_PARALLELISM - 2)
            val release = CountDownLatch(1)
            val blockers =
                List(SharedDispatchers.IO_PARALLELISM) {
                    launch(SharedDispatchers.blockingIo) {
                        entered.countDown()
                        release.await()
                    }
                }
            val probe = CompletableDeferred<Unit>()
            val probeJob = launch(SharedDispatchers.blockingIo) { probe.complete(Unit) }
            try {
                assertTrue(entered.await(10, TimeUnit.SECONDS), "blockingIo never saturated")
                ServerSocket(0).use { sgeServer ->
                    val srv =
                        thread(isDaemon = true) {
                            sgeServer.accept().use { sock ->
                                val r = sock.getInputStream().bufferedReader()
                                r.readLine()
                                sock.getOutputStream().run {
                                    write(ByteArray(32) + '\n'.code.toByte())
                                    flush()
                                    if (r.readLine()?.startsWith("A\t") == true) {
                                        write("A\tExample\tOK\tlogin-key\n".toByteArray(Charsets.ISO_8859_1))
                                        flush()
                                    }
                                }
                            }
                        }
                    val sge = container.sgeClientFactory.create()
                    val events = Channel<SgeEvent>(Channel.UNLIMITED)
                    val sgeCollector = launch(start = CoroutineStart.UNDISPATCHED) { sge.eventFlow.collect { events.send(it) } }
                    try {
                        assertTrue(
                            withTimeout(10.seconds) { sge.connect(SgeSettings("127.0.0.1", sgeServer.localPort, ByteArray(0), false)) },
                        )
                        sge.login("Example", "secret")
                        assertIs<SgeEvent.SgeLoginSucceededEvent>(withTimeout(10.seconds) { events.receive() })
                    } finally {
                        sgeCollector.cancel()
                        sge.close()
                        srv.join(2000)
                    }
                }
                client.connect("KEY")
                withTimeout(10.seconds) { prompted.await() }
                withFakeLichVmAgent { fake ->
                    val agent = container.createLichVmSocketAgent()
                    agent.connect(LichVmSession("s1", fake.url, FakeLichVmAgent.DEFAULT_TOKEN))
                    withTimeout(10.seconds) { agent.start(LichVmCharacter("Tholan", "GS4", "STORM", listOf("KEY=k")), LichVmUploads()) }
                    agent.abort()
                }
                assertFalse(probe.isCompleted, "blockingIo had an idle slot")
            } finally {
                release.countDown()
                withTimeout(10.seconds) { probe.await() }
                probeJob.cancelAndJoin()
                blockers.forEach { it.cancelAndJoin() }
                collector.cancel()
                client.close()
                registry.close()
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
        expectOk: Boolean = true,
    ): List<List<String>> {
        val launched = CopyOnWriteArrayList<List<String>>()
        val listeners = CopyOnWriteArrayList<ServerSocket>()
        val container =
            testAppContainer(dir, Dispatchers.IO, { argv ->
                launched += argv
                listeners +=
                    ServerSocket(
                        argv
                            .single(::isListenerArg)
                            .substringAfter('=')
                            .toInt()
                            .also { assertTrue(it > 0) },
                    )
                FakeProxy()
            })
        val starter =
            GameStarter { connection ->
                try {
                    if (count > 1 && launched.size == 1) withTimeout(5.seconds) { while (launched.size < 2) delay(5) }
                    true
                } finally {
                    connection.client.close().also { connection.windowRegistry.close() }
                }
            }
        val creds = SimuGameCredentials("game.example", 1, "KEY")
        val results = List(count) { async(Dispatchers.IO) { container.connectToGameUseCase(creds, settings, starter) } }
        try {
            withTimeout(10.seconds) { results.forEach { assertEquals(expectOk, it.await() == GameConnectResult.Started) } }
            return launched.toList()
        } finally {
            withContext(NonCancellable) { results.forEach { it.cancelAndJoin() } }
            listeners.forEach { it.close() }
            container.close()
        }
    }

    @Test
    fun ephemeralProxyPortsAndUpstreamGamePortsArePreservedForEachTrigger() =
        runBlocking {
            val listen = launchProxy(ConnectionProxySettings(true, "proxy --listen={port} --upstream {host}:{port}", "127.0.0.1", "0"), 2)
            assertEquals(2, listen.map { it.single(::isListenerArg) }.toSet().size)
            assertTrue(listen.all { "game.example:1" in it })
            val singles =
                listOf(
                    ConnectionProxySettings(true, "proxy --listen=0 --upstream {host}:{port}", "127.0.0.1", "0"),
                    ConnectionProxySettings(true, "lich -g {host}:{port}", null, null),
                    ConnectionProxySettings(true, "lich -g {host}:{port} --detachable-client={port}", null, null),
                    ConnectionProxySettings(true, "lich --headless -g {host}:{port}", null, "0"),
                ).map { launchProxy(it).single() }
            assertTrue(singles.all { "game.example:1" in it && it.single(::isListenerArg).substringAfter('=').toInt() !in listOf(0, 1) })
            for (cmd in listOf("proxy --upstream {host}:{port}", "lich --detachable-client -g {host}:{port}")) {
                assertTrue(launchProxy(ConnectionProxySettings(true, cmd, null, "0"), expectOk = false).isEmpty())
            }
        }

    @Test
    fun aQueuedProxyLaunchReportsGateWaitSeparatelyFromDialTime() =
        runBlocking {
            val handoffs = CopyOnWriteArrayList<Pair<Double, Double>>()
            val container = testAppContainer(dir, Dispatchers.IO, FakeProxyFactory()) { d, _, _, g -> handoffs.add(d to g) }
            val server = ServerSocket(0)
            val release = CompletableDeferred<Unit>()
            val started = CopyOnWriteArrayList<GameConnection>()
            val starter =
                GameStarter { connection ->
                    started += connection
                    if (started.size == 1) release.await()
                    true
                }
            val dial =
                suspend {
                    container.connectToGameUseCase(SimuGameCredentials("game.example", 1, "KEY"), proxyTo(server.localPort), starter)
                }
            val launches = mutableListOf(async(Dispatchers.IO) { dial() })
            try {
                withTimeout(5.seconds) { while (started.isEmpty()) delay(5) }
                launches += async(Dispatchers.IO, start = CoroutineStart.UNDISPATCHED) { dial() }
                delay(500)
                release.complete(Unit)
                launches.forEach { assertEquals(GameConnectResult.Started, it.await()) }
                assertTrue(handoffs[0].second < 200.0 && handoffs[1].second >= 400.0 && handoffs[1].first < handoffs[1].second, "$handoffs")
            } finally {
                withContext(NonCancellable) { launches.forEach { it.cancelAndJoin() } }
                started.forEach { c -> c.client.close().also { c.windowRegistry.close() } }
                server.close()
                container.close()
            }
        }
}
