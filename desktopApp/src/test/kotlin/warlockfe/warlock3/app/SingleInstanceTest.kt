package warlockfe.warlock3.app

import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.WindowPosition
import co.touchlab.kermit.Logger
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import warlockfe.warlock3.compose.model.GameState
import warlockfe.warlock3.compose.model.WindowBounds
import warlockfe.warlock3.core.sge.SgeSettings
import java.io.File
import java.io.InputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.nio.file.Files
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

class SingleInstanceTest {
    private val logger = Logger.withTag("SingleInstanceTest")

    @Test
    fun `payload round-trips every field`() {
        val request =
            LaunchRequest(
                autoConnectName = "Bob & Alice / 100% = \"best\"",
                width = 1280,
                height = 720,
                positionX = -4,
                positionY = 99,
                host = "game.example.com",
                port = 4900,
                key = "KEY+/=&% \u00fc",
                salFile = "/tmp/My Games/a&b.sal",
                sgeHost = "eaccess.play.net",
                sgePort = 7910,
                sgeSecure = false,
                exitOnDisconnect = true,
                tabbed = true,
            )
        assertEquals(request, LaunchRequest.fromPayload(request.toPayload()))
        assertEquals(LaunchRequest(), LaunchRequest.fromPayload(LaunchRequest().toPayload()))
        assertEquals(request, LaunchRequest.fromPayload("\uFEFF" + request.toPayload()))
        assertNull(LaunchRequest.fromPayload(""))
    }

    @Test
    fun `payload distinguishes an absent field from an explicitly empty one`() {
        val absent = LaunchRequest(host = "game.example.com", port = 4900)
        val emptyKey = LaunchRequest(host = "game.example.com", port = 4900, key = "")
        assertEquals(absent, LaunchRequest.fromPayload(absent.toPayload()))
        assertEquals(emptyKey, LaunchRequest.fromPayload(emptyKey.toPayload()))
        // Only the explicit key makes this a login target; an absent key must stay absent.
        assertFalse(absent.hasLoginTarget)
        assertTrue(emptyKey.hasLoginTarget)
    }

    @Test
    fun `a forwarded empty key reaches the primary as present`() {
        withTempDir { dir ->
            val portFile = File(dir, "single_instance.port")
            val received = LinkedBlockingQueue<LaunchRequest>()
            val server =
                assertNotNull(
                    SingleInstanceHelper.acquireOrDelegate(portFile, logger, LaunchRequest()) { request, _, _ ->
                        received.offer(request)
                        true
                    },
                )
            try {
                val request = LaunchRequest(host = "game.example.com", port = 4900, key = "")
                assertTrue(SingleInstanceHelper.tryDelegateToExisting(portFile, request, logger))
                // An empty key must arrive empty, not absent: absent would auto-connect the last character.
                assertEquals(request, received.poll(5, TimeUnit.SECONDS))
            } finally {
                server.close()
            }
        }
    }

    @Test
    fun `payload tolerates bad numbers`() {
        // Fields in constructor order, so a bad number decodes as absent rather than failing the launch.
        val fields = listOf("", "wide", "720", "nope", "", "", "nope", "", "", "", "", "sometimes", "", "perhaps")
        val decoded = LaunchRequest.fromPayload(fields.joinToString("|"))
        assertNull(decoded?.width)
        assertEquals(720, decoded?.height)
        assertNull(decoded?.port)
        assertNull(decoded?.sgeSecure)
        assertEquals(false, decoded?.exitOnDisconnect)
        assertEquals(false, decoded?.tabbed)
        assertNull(LaunchRequest.fromPayload("only|two"))
    }

    @Test
    fun `tabbed flag round-trips and an unknown token stays windowed`() {
        val tabbed = LaunchRequest(host = "game.example.com", port = 4900, key = "KEY", tabbed = true)
        assertEquals(tabbed, LaunchRequest.fromPayload(tabbed.toPayload()))
        val windowed = LaunchRequest(tabbed = false)
        assertEquals(windowed, LaunchRequest.fromPayload(windowed.toPayload()))
        assertFalse(assertNotNull(LaunchRequest.fromPayload(windowed.toPayload())).tabbed)
        val fields = MutableList(14) { "" }
        fields[13] = "sometimes"
        assertFalse(assertNotNull(LaunchRequest.fromPayload(fields.joinToString("|"))).tabbed)
    }

    @Test
    fun `forwarded launches join an open window only when tabbed`() {
        val opened = mutableListOf<GameState>()
        val first = GameState()
        val second = GameState()
        val open = GameWindowGroup(1, first)
        val later = GameWindowGroup(3, second)
        val closing = GameWindowGroup(2, GameState()).also { group -> runBlocking { group.closeTabs { } } }
        assertTrue(closing.closing)

        // Only non-closing windows are eligible, and the first one wins.
        val tabbed = GameState()
        openForwardedTab(LaunchRequest(tabbed = true), tabbed, listOf(closing, open, later)) { opened += it }
        assertEquals(listOf(first, tabbed), open.tabs.toList())
        assertSame(tabbed, open.activeTab)
        assertEquals(listOf(second), later.tabs.toList())
        assertSame(second, later.activeTab)
        assertTrue(opened.isEmpty())

        // Nothing left to join: a tabbed launch falls back to its own window.
        val orphan = GameState()
        openForwardedTab(LaunchRequest(tabbed = true), orphan, listOf(closing)) { opened += it }
        assertEquals(listOf(orphan), opened)

        val lone = GameState()
        openForwardedTab(LaunchRequest(tabbed = true), lone, emptyList()) { opened += it }
        assertEquals(listOf(orphan, lone), opened)

        // A default launch keeps its own window even when one is open.
        val windowed = GameState()
        openForwardedTab(LaunchRequest(), windowed, listOf(open)) { opened += it }
        assertEquals(listOf(orphan, lone, windowed), opened)
        assertEquals(listOf(first, tabbed), open.tabs.toList())
    }

    @Test
    fun `a forwarded launch resolves omitted SGE options against the standard defaults`() {
        val certificate = byteArrayOf(1, 2, 3)
        val standard = SgeSettings("eaccess.play.net", 7910, certificate, secure = true)
        // The primary may have started with overrides of its own; a forwarded launch that omits the
        // flags must still default to TLS exactly as it would in a fresh process.
        val sgeLaunch = SgeLaunchSettings(standard, host = "sge.example.com", port = 6555, secure = false)
        assertEquals("sge.example.com", sgeLaunch.primary.host)
        assertEquals(6555, sgeLaunch.primary.port)
        assertFalse(sgeLaunch.primary.secure)
        val forwarded = LaunchRequest(autoConnectName = "Alice")
        val resolved = assertNotNull(sgeLaunch.forwardedGameState(forwarded).sgeSettings)
        assertEquals(standard.host, resolved.host)
        assertEquals(standard.port, resolved.port)
        assertTrue(resolved.secure)
        assertTrue(resolved.certificate === certificate)
        // The leak this guards: resolving against the primary's overrides would turn a launch plaintext.
        // An explicitly forwarded flag still wins over the defaults.
        assertFalse(assertNotNull(sgeLaunch.forwardedGameState(LaunchRequest(sgeSecure = false)).sgeSettings).secure)
    }

    @Test
    fun `a forwarded request reaches the server`() {
        withTempDir { dir ->
            val portFile = File(dir, "single_instance.port")
            val received = LinkedBlockingQueue<LaunchRequest>()
            val server =
                assertNotNull(
                    SingleInstanceHelper.acquireOrDelegate(portFile, logger, LaunchRequest()) { request, _, _ ->
                        received.offer(request)
                        true
                    },
                )
            try {
                val request = LaunchRequest(autoConnectName = "Alice", key = "kJ&1", exitOnDisconnect = true)
                assertTrue(SingleInstanceHelper.tryDelegateToExisting(portFile, request, logger))
                assertEquals(request, received.poll(5, TimeUnit.SECONDS))
            } finally {
                server.close()
            }
        }
    }

    @Test
    fun `closing the endpoint hangs up its client and stops the listener`() {
        withTempDir { dir ->
            val portFile = File(dir, "single_instance.port")
            val server = assertNotNull(SingleInstanceHelper.acquireOrDelegate(portFile, logger, LaunchRequest()) { _, _, _ -> true })
            try {
                Socket().use { client ->
                    client.connect(InetSocketAddress("127.0.0.1", server.localPort), 2000)
                    client.soTimeout = 10_000
                    // A client that never sends a line leaves the listener blocked in readLine.
                    Thread.sleep(500)
                    val closeStarted = System.nanoTime()
                    server.close()
                    // close() returns only after the listener stopped, which needs the client hung
                    // up; waiting for the client's own read timeout would take the full 3 seconds.
                    val closeMillis = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - closeStarted)
                    assertTrue(closeMillis < 2_000, "close took ${closeMillis}ms")
                    val readStarted = System.nanoTime()
                    val read = runCatching { client.getInputStream().read() }
                    assertTrue(read.isFailure || read.getOrNull() == -1)
                    assertTrue(TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - readStarted) < 2_000)
                }
            } finally {
                server.close()
            }
            // Closing retires the published endpoint too, not just the sockets, and is idempotent.
            assertFalse(portFile.exists())
            server.close()
            assertFalse(portFile.exists())
        }
    }

    @Test
    fun `a refused launch is not acknowledged`() {
        withTempDir { dir ->
            val portFile = File(dir, "single_instance.port")
            val server = assertNotNull(SingleInstanceHelper.acquireOrDelegate(portFile, logger, LaunchRequest()) { _, _, _ -> false })
            try {
                // No "OK": the caller starts its own process rather than exiting with no window.
                assertFalse(SingleInstanceHelper.tryDelegateToExisting(portFile, LaunchRequest(), logger))
                // The refusal came from a live primary, so its endpoint stays published for the
                // next launch instead of looking stale.
                assertTrue(portFile.exists())
                assertEquals(endpointOf(server), portFile.readText().trim())
            } finally {
                server.close()
            }
            assertFalse(portFile.exists())
        }
    }

    @Test
    fun `a refused launch keeps the live primary's endpoint for the next launch`() {
        withTempDir { dir ->
            val portFile = File(dir, "single_instance.port")
            val received = LinkedBlockingQueue<LaunchRequest>()
            val primary =
                assertNotNull(
                    SingleInstanceHelper.acquireOrDelegate(portFile, logger, LaunchRequest()) { request, _, _ ->
                        // Slow startup: everything but the next real launch is refused.
                        val accepted = request.autoConnectName == "Second"
                        if (accepted) received.offer(request)
                        accepted
                    },
                )
            try {
                // A refusal from the live primary must not read as a stale endpoint.
                assertFalse(SingleInstanceHelper.tryDelegateToExisting(portFile, LaunchRequest(autoConnectName = "First"), logger))
                assertTrue(portFile.exists())
                assertEquals(endpointOf(primary), portFile.readText().trim())
                // A refused launch runs on its own without publishing over the primary's endpoint.
                var refused = false
                assertNull(
                    SingleInstanceHelper.acquireOrDelegate(
                        portFile,
                        logger,
                        LaunchRequest(autoConnectName = "Third"),
                        onRefused = { refused = true },
                    ) { _, _, _ -> error("a refused launch must not become the primary") },
                )
                assertTrue(refused)
                assertEquals(endpointOf(primary), portFile.readText().trim())
                // The next launch still reaches the original primary rather than a third process.
                val second = LaunchRequest(autoConnectName = "Second")
                assertTrue(SingleInstanceHelper.tryDelegateToExisting(portFile, second, logger))
                assertEquals(second, received.poll(5, TimeUnit.SECONDS))
            } finally {
                primary.close()
            }
        }
    }

    @Test
    fun `an endpoint that vanishes after an unknown launch reply is not discarded`() {
        withTempDir { dir ->
            val portFile = File(dir, "single_instance.port")
            // Something else holds the port and replies, but not as an accepting Warlock would.
            val token = "other"
            ServerSocket(0, 50, InetAddress.getByName("127.0.0.1")).use { other ->
                val published = "${other.localPort}:$token"
                portFile.writeText(published)
                thread(isDaemon = true) {
                    other.accept().use { socket ->
                        val input = socket.getInputStream().bufferedReader(Charsets.UTF_8)
                        val output = socket.getOutputStream().bufferedWriter(Charsets.UTF_8)
                        input.readLine()
                        output.write("WARLOCK:$token\n")
                        output.flush()
                        input.readLine()
                        input.readLine()
                        output.write("NOPE\n")
                        output.flush()
                        // A delivered launch stays unknown, even if the port itself is gone.
                        other.close()
                    }
                }
                assertTrue(SingleInstanceHelper.tryDelegateToExisting(portFile, LaunchRequest(), logger))
                assertEquals(published, portFile.readText())
            }
        }
    }

    @Test
    fun `a reused port that closes without a Warlock token is retired promptly`() {
        withTempDir { dir ->
            val portFile = File(dir, "single_instance.port")
            val hello = LinkedBlockingQueue<String>()
            // Something else now owns the port and hangs up at once: with no ownership proof the
            // endpoint is stale, not a live primary that might still accept the launch.
            ServerSocket(0, 50, InetAddress.getByName("127.0.0.1")).use { other ->
                portFile.writeText("${other.localPort}:gone")
                thread(isDaemon = true) {
                    while (true) {
                        val socket = runCatching { other.accept() }.getOrNull() ?: break
                        socket.use {
                            it.soTimeout = 2_000
                            runCatching { it.getInputStream().bufferedReader(Charsets.UTF_8).readLine() }
                                .getOrNull()
                                ?.let { line -> hello.offer(line) }
                        }
                    }
                }
                val delegated = CompletableDeferred<Boolean>()
                val started = System.nanoTime()
                thread(isDaemon = true) {
                    delegated.complete(SingleInstanceHelper.tryDelegateToExisting(portFile, LaunchRequest(), logger))
                }
                // The probe must reach the socket and prove ownership before deciding: rejecting the
                // endpoint without opening it would prove nothing about the handshake.
                assertEquals("_hello=gone", hello.poll(2, TimeUnit.SECONDS))
                // Bounded so a regression that polls forever fails here instead of hanging the test.
                assertFalse(runBlocking { withTimeout(2_000) { delegated.await() } })
                val elapsed = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started)
                assertTrue(elapsed < 2_000, "delegation took ${elapsed}ms")
                assertFalse(portFile.exists())
            }
        }
    }

    @Test
    fun `stale port files are discarded`() {
        withTempDir { dir ->
            val file = File(dir, "single_instance.port").apply { writeText("not a port") }
            assertFalse(SingleInstanceHelper.tryDelegateToExisting(file, LaunchRequest(), logger))
            assertFalse(file.exists())
        }
        withTempDir { dir ->
            // A port no socket can ever bind still takes the locked cleanup path, not a crash.
            val file = File(dir, "single_instance.port").apply { writeText("65536") }
            assertFalse(SingleInstanceHelper.tryDelegateToExisting(file, LaunchRequest(), logger))
            assertFalse(file.exists())
        }
        withTempDir { dir ->
            val file = File(dir, "single_instance.port")
            val port = ServerSocket(0).use { it.localPort }
            file.writeText(port.toString())
            assertFalse(SingleInstanceHelper.tryDelegateToExisting(file, LaunchRequest(), logger))
            assertFalse(file.exists())
        }
    }

    @Test
    fun `a failed probe does not delete a successor endpoint`() {
        withTempDir { dir ->
            val portFile = File(dir, "single_instance.port")
            val received = LinkedBlockingQueue<LaunchRequest>()
            val successor =
                assertNotNull(
                    SingleInstanceHelper.acquireOrDelegate(portFile, logger, LaunchRequest()) { request, _, _ ->
                        received.offer(request)
                        true
                    },
                )
            try {
                val successorEndpoint = endpointOf(successor)
                // Any port this live socket holds cannot also be the dead one picked below.
                val deadPort = ServerSocket(0).use { it.localPort }
                portFile.writeText("$deadPort:dead")

                var publishedDuringCleanup = false
                val delegated =
                    SingleInstanceHelper.tryDelegateToExisting(portFile, LaunchRequest(), logger) {
                        // A successor publishes its endpoint between the failed probe and cleanup.
                        publishedDuringCleanup = true
                        portFile.writeText(successorEndpoint)
                    }

                assertFalse(delegated)
                assertTrue(publishedDuringCleanup)
                // The failed probe must not delete the endpoint that replaced it, and it stays reachable.
                assertEquals(successorEndpoint, portFile.readText().trim())
                val request = LaunchRequest(autoConnectName = "Alice")
                assertTrue(SingleInstanceHelper.tryDelegateToExisting(portFile, request, logger))
                assertEquals(request, received.poll(5, TimeUnit.SECONDS))
            } finally {
                successor.close()
            }
        }
    }

    @Test
    fun `a launch that timed out is not registered when the consumer resumes`() {
        val admission = LaunchAdmission(timeoutMillis = 100)
        val registered = mutableListOf<LaunchRequest>()

        assertFalse(admission.admit(LaunchRequest(autoConnectName = "Alice")))

        // Compose resumes the consumer only after the sender gave up; the queued request must not
        // open a window (and start a login) while that sender starts its own process.
        val pending = runBlocking { withTimeout(2_000) { admission.requests.receive() } }
        assertFalse(admission.accept(pending) { registered.add(pending.request) })
        assertTrue(registered.isEmpty())
    }

    @Test
    fun `an accepted launch is acknowledged after its window is registered`() {
        val admission = LaunchAdmission(timeoutMillis = 10_000)
        val result = CompletableDeferred<Boolean>()
        val sender = thread(isDaemon = true) { result.complete(admission.admit(LaunchRequest())) }

        val pending = runBlocking { withTimeout(2_000) { admission.requests.receive() } }
        assertTrue(admission.accept(pending) {})
        sender.join(2_000)
        assertFalse(sender.isAlive)
        assertEquals(true, runBlocking { result.await() })
    }

    @Test
    fun `refusing pending launches releases a waiting sender`() {
        val admission = LaunchAdmission(timeoutMillis = 10_000)
        val result = CompletableDeferred<Boolean>()
        val sender = thread(isDaemon = true) { result.complete(admission.admit(LaunchRequest())) }

        // The request is queued, so the sender is waiting for the consumer's decision.
        runBlocking { withTimeout(2_000) { admission.requests.receive() } }
        val started = System.nanoTime()
        admission.refuseAll()

        sender.join(2_000)
        assertFalse(sender.isAlive)
        assertEquals(false, runBlocking { result.await() })
        assertTrue(TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started) < 2_000)
    }

    @Test
    fun `a blocked client does not hold up the launches behind it`() {
        withTempDir { dir ->
            val portFile = File(dir, "single_instance.port")
            val received = LinkedBlockingQueue<LaunchRequest>()
            val server =
                assertNotNull(
                    SingleInstanceHelper.acquireOrDelegate(portFile, logger, LaunchRequest()) { request, _, _ ->
                        received.offer(request)
                        true
                    },
                )
            try {
                Socket().use { blocked ->
                    blocked.connect(InetSocketAddress("127.0.0.1", server.localPort), 2_000)
                    blocked.soTimeout = 10_000
                    // This client never sends a line, so its handler is stuck in readLine.
                    Thread.sleep(300)
                    val started = System.nanoTime()
                    val request = LaunchRequest(autoConnectName = "Alice")
                    assertTrue(
                        SingleInstanceHelper.tryDelegateToExisting(portFile, request, logger, replyTimeoutMillis = 2_000),
                    )
                    assertEquals(request, received.poll(2, TimeUnit.SECONDS))
                    val elapsed = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started)
                    assertTrue(elapsed < 1_500, "delegation took ${elapsed}ms")
                }
            } finally {
                server.close()
            }
        }
    }

    @Test
    fun `a launch that expires behind a blocked client is neither acknowledged nor registered`() {
        withTempDir { dir ->
            val portFile = File(dir, "single_instance.port")
            val admission = LaunchAdmission(timeoutMillis = 10_000)
            val registered = mutableListOf<LaunchRequest>()
            val server =
                assertNotNull(
                    SingleInstanceHelper.acquireOrDelegate(portFile, logger, LaunchRequest()) { request, budget, id ->
                        admission.admit(request, budget, id)
                    },
                )
            try {
                Socket().use { blocked ->
                    blocked.connect(InetSocketAddress("127.0.0.1", server.localPort), 2_000)
                    blocked.soTimeout = 10_000
                    Thread.sleep(300)
                    // No consumer answers, so the request expires inside the caller's own deadline.
                    assertFalse(
                        SingleInstanceHelper.tryDelegateToExisting(
                            portFile,
                            LaunchRequest(autoConnectName = "Alice"),
                            logger,
                            replyTimeoutMillis = 2_000,
                        ),
                    )
                    // The caller starts its own process, but the primary is alive and keeps its endpoint.
                    assertTrue(portFile.exists())
                    // Its timeout claimed the queued request, so it cannot register a window later.
                    val pending = runBlocking { withTimeout(2_000) { admission.requests.receive() } }
                    assertFalse(admission.accept(pending) { registered.add(pending.request) })
                    assertTrue(registered.isEmpty())
                }
            } finally {
                server.close()
            }
        }
    }

    @Test
    fun `an expired launch is not registered after its cutoff`() {
        val admission = LaunchAdmission(timeoutMillis = 10_000)
        val registered = mutableListOf<LaunchRequest>()
        // Its caller's deadline has passed, but the timeout path has not settled it yet.
        val expired = PendingLaunch(LaunchRequest(autoConnectName = "Alice"), System.currentTimeMillis() - 1)

        assertFalse(admission.accept(expired) { registered.add(expired.request) })
        assertTrue(registered.isEmpty())
        assertEquals(false, runBlocking { expired.decision.await() })
    }

    @Test
    fun `the listener cuts a stalled payload read at the caller's deadline`() {
        withTempDir { dir ->
            val portFile = File(dir, "single_instance.port")
            val server = assertNotNull(SingleInstanceHelper.acquireOrDelegate(portFile, logger, LaunchRequest()) { _, _, _ -> true })
            try {
                Socket().use { client ->
                    client.connect(InetSocketAddress("127.0.0.1", server.localPort), 2_000)
                    client.soTimeout = 5_000
                    client.greet(server.token)
                    val deadline = System.currentTimeMillis() + 700
                    // The deadline arrives, the payload never does: the listener must not sit on its
                    // own 2-second default while the caller's process has already given up.
                    client.getOutputStream().bufferedWriter(Charsets.UTF_8).run {
                        write("_deadline=$deadline\n")
                        flush()
                    }
                    val started = System.nanoTime()
                    // The missing frame stops the read at the cutoff: a definite refusal, not a wait
                    // for the listener's own timeout or a silent close the sender cannot interpret.
                    assertEquals("NO", client.getInputStream().bufferedReader(Charsets.UTF_8).readLine())
                    val elapsed = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started)
                    assertTrue(elapsed < 1_500, "listener waited ${elapsed}ms")
                }
            } finally {
                server.close()
            }
        }
    }

    @Test
    fun `a payload that completes after its deadline is never admitted`() {
        withTempDir { dir ->
            val portFile = File(dir, "single_instance.port")
            val admission = LaunchAdmission(timeoutMillis = 10_000)
            val callbackRan = CountDownLatch(1)
            val server =
                assertNotNull(
                    SingleInstanceHelper.acquireOrDelegate(portFile, logger, LaunchRequest()) { request, budget, id ->
                        callbackRan.countDown()
                        admission.admit(request, budget, id)
                    },
                )
            try {
                Socket().use { client ->
                    client.connect(InetSocketAddress("127.0.0.1", server.localPort), 2_000)
                    client.soTimeout = 5_000
                    client.greet(server.token)
                    val output = client.getOutputStream()
                    // The default payload is short: keep the cutoff early enough that the trickled
                    // line still completes only after it.
                    val deadline = System.currentTimeMillis() + 600
                    output.write("_deadline=$deadline\n".toByteArray(Charsets.UTF_8))
                    output.flush()
                    // Trickle the payload: every chunk resets the listener's read timeout, so only an
                    // absolute cutoff ends the read before the line completes.
                    val payload = "${LaunchRequest(autoConnectName = "Alice").toPayload()}\n"
                    val finishedTrickling = AtomicBoolean(false)
                    val trickler =
                        thread(isDaemon = true) {
                            payload.chunked(4).forEach { chunk ->
                                Thread.sleep(200)
                                runCatching {
                                    output.write(chunk.toByteArray(Charsets.UTF_8))
                                    output.flush()
                                }
                            }
                            finishedTrickling.set(true)
                        }
                    val started = System.nanoTime()
                    // The completed line was too late to act on: an explicit refusal, not a silent close
                    // the sender would have to treat as unknown.
                    assertEquals("NO", client.getInputStream().bufferedReader(Charsets.UTF_8).readLine())
                    val elapsed = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started)
                    assertTrue(elapsed < 1_500, "the listener waited ${elapsed}ms")
                    // Proof the read stopped at the cutoff rather than consuming the whole late line.
                    assertFalse(finishedTrickling.get(), "the listener read the whole late payload")
                    trickler.join(5_000)
                }
                // No window may open once the caller has fallen back to its own process.
                assertEquals(1L, callbackRan.count)
                assertNull(admission.requests.tryReceive().getOrNull())
            } finally {
                server.close()
            }
        }
    }

    @Test
    fun `an unterminated payload is never admitted`() {
        withTempDir { dir ->
            val portFile = File(dir, "single_instance.port")
            val admission = LaunchAdmission(timeoutMillis = 10_000)
            val callbackRan = CountDownLatch(1)
            val server =
                assertNotNull(
                    SingleInstanceHelper.acquireOrDelegate(portFile, logger, LaunchRequest()) { request, budget, id ->
                        callbackRan.countDown()
                        admission.admit(request, budget, id)
                    },
                )
            try {
                Socket().use { client ->
                    client.connect(InetSocketAddress("127.0.0.1", server.localPort), 2_000)
                    client.soTimeout = 5_000
                    client.greet(server.token)
                    client.getOutputStream().run {
                        write("_deadline=${System.currentTimeMillis() + 9_000}\n".toByteArray(Charsets.UTF_8))
                        write(LaunchRequest(autoConnectName = "Alice").toPayload().toByteArray(Charsets.UTF_8))
                        flush()
                    }
                    // EOF must not frame a payload: only newline-terminated lines reach admission.
                    client.shutdownOutput()
                    assertEquals("NO", client.getInputStream().bufferedReader(Charsets.UTF_8).readLine())
                }
                assertEquals(1L, callbackRan.count)
                assertNull(admission.requests.tryReceive().getOrNull())
            } finally {
                server.close()
            }
        }
    }

    @Test
    fun `an unrecognized reply after a delivered launch is unknown, not a stale endpoint`() {
        withTempDir { dir ->
            val portFile = File(dir, "single_instance.port")
            // A primary that receives the launch but answers with an unknown frame: that cannot prove
            // the window was not registered, so it must confirm instead of retiring the endpoint.
            ServerSocket(0, 50, InetAddress.getByName("127.0.0.1")).use { primary ->
                val token = "primary"
                portFile.writeText("${primary.localPort}:$token")
                val launches = AtomicInteger()
                val queries = AtomicInteger()
                thread(isDaemon = true) {
                    while (true) {
                        val client = runCatching { primary.accept() }.getOrNull() ?: break
                        thread(isDaemon = true) {
                            client.use {
                                runCatching {
                                    val input = it.getInputStream().bufferedReader(Charsets.UTF_8)
                                    val output = it.getOutputStream()
                                    if (input.readLine() != "_hello=$token") return@use
                                    output.write("WARLOCK:$token\n".toByteArray(Charsets.UTF_8))
                                    output.flush()
                                    val line = input.readLine() ?: return@use
                                    if (line.startsWith("_query=")) {
                                        queries.incrementAndGet()
                                        output.write("OK\n".toByteArray(Charsets.UTF_8))
                                    } else {
                                        launches.incrementAndGet()
                                        output.write("HUH\n".toByteArray(Charsets.UTF_8))
                                    }
                                    output.flush()
                                }
                            }
                        }
                    }
                }
                assertTrue(
                    SingleInstanceHelper.tryDelegateToExisting(
                        portFile,
                        LaunchRequest(autoConnectName = "Alice"),
                        logger,
                        replyTimeoutMillis = 300,
                    ),
                )
                // One delivery, one confirmation, and no duplicate launch or deleted endpoint.
                assertEquals(1, launches.get())
                assertEquals(1, queries.get())
                assertTrue(portFile.exists())
            }
        }
    }

    @Test
    fun `a reply held past the caller's deadline is resolved as delegated`() {
        withTempDir { dir ->
            val portFile = File(dir, "single_instance.port")
            val admission = LaunchAdmission(timeoutMillis = 10_000)
            val registered = CountDownLatch(1)
            val replyHeld = CountDownLatch(1)
            val heldOnce = AtomicBoolean(false)
            val server =
                assertNotNull(
                    SingleInstanceHelper.acquireOrDelegate(
                        portFile,
                        logger,
                        request = LaunchRequest(),
                        onQuery = admission::statusOf,
                    ) { request, budget, id ->
                        val accepted = admission.admit(request, budget, id)
                        // Delay only the first reply past the caller's deadline; the read-only
                        // confirmation that follows must be answered from the admission already made.
                        if (accepted && heldOnce.compareAndSet(false, true)) {
                            registered.countDown()
                            replyHeld.await(5, TimeUnit.SECONDS)
                        }
                        accepted
                    },
                )
            try {
                thread(isDaemon = true) {
                    val pending = runBlocking { withTimeout(5_000) { admission.requests.receive() } }
                    admission.accept(pending) {}
                }
                // The window is registered, but the "OK" misses the caller's own cutoff. Falling
                // back would start a second process for a launch that is already on screen.
                assertTrue(
                    SingleInstanceHelper.tryDelegateToExisting(
                        portFile,
                        LaunchRequest(autoConnectName = "Alice"),
                        logger,
                        replyTimeoutMillis = 500,
                    ),
                )
                assertTrue(registered.await(5, TimeUnit.SECONDS))
                // The confirmation reused the launch id, so it queued no second window.
                assertNull(admission.requests.tryReceive().getOrNull())
            } finally {
                replyHeld.countDown()
                server.close()
            }
        }
    }

    @Test
    fun `a launch and its first confirmation reply both held past their deadlines still delegate`() {
        withTempDir { dir ->
            val portFile = File(dir, "single_instance.port")
            val admission = LaunchAdmission(timeoutMillis = 10_000)
            val registered = CountDownLatch(1)
            val launchReplyHeld = CountDownLatch(1)
            val querySeen = CountDownLatch(1)
            val queryHeld = CountDownLatch(1)
            val server =
                assertNotNull(
                    SingleInstanceHelper.acquireOrDelegate(
                        portFile,
                        logger,
                        request = LaunchRequest(),
                        onQuery = { id ->
                            // Hold every confirmation past its own deadline: the primary is alive and
                            // has registered the window, so the caller must keep asking, not fall back.
                            querySeen.countDown()
                            queryHeld.await(5, TimeUnit.SECONDS)
                            admission.statusOf(id)
                        },
                    ) { request, budget, id ->
                        val accepted = admission.admit(request, budget, id)
                        if (accepted) {
                            registered.countDown()
                            launchReplyHeld.await(5, TimeUnit.SECONDS)
                        }
                        accepted
                    },
                )
            try {
                thread(isDaemon = true) {
                    val pending = runBlocking { withTimeout(5_000) { admission.requests.receive() } }
                    admission.accept(pending) {}
                }
                val delegated = CompletableDeferred<Boolean>()
                thread(isDaemon = true) {
                    delegated.complete(
                        SingleInstanceHelper.tryDelegateToExisting(
                            portFile,
                            LaunchRequest(autoConnectName = "Alice"),
                            logger,
                            replyTimeoutMillis = 500,
                        ),
                    )
                }
                assertTrue(registered.await(5, TimeUnit.SECONDS))
                assertTrue(querySeen.await(5, TimeUnit.SECONDS))
                // Both the launch's "OK" and the confirmation replies miss their deadlines for longer
                // than confirmLaunch's old 2-second cutoff; the primary is alive and holds the window.
                Thread.sleep(SingleInstanceHelper.DEFAULT_TIMEOUT_MILLIS + 1_000)
                queryHeld.countDown()
                // The read-only query answers from admission: never a second process for this window.
                assertEquals(true, runBlocking { withTimeout(10_000) { delegated.await() } })
                assertNull(admission.requests.tryReceive().getOrNull())
            } finally {
                launchReplyHeld.countDown()
                queryHeld.countDown()
                server.close()
            }
        }
    }

    @Test
    fun `teardown claims a socket at the read to admission handoff`() {
        withTempDir { dir ->
            val portFile = File(dir, "single_instance.port")
            val admission = LaunchAdmission(timeoutMillis = 10_000)
            val payloadRead = CountDownLatch(1)
            val proceed = CountDownLatch(1)
            val shutdownBegan = CountDownLatch(1)
            val server =
                assertNotNull(
                    SingleInstanceHelper.acquireOrDelegate(
                        portFile,
                        logger,
                        request = LaunchRequest(),
                        onBeginShutdown = { shutdownBegan.countDown() },
                    ) { request, budget, id ->
                        admission.admit(request, budget, id)
                    },
                )
            server.afterPayloadRead = {
                payloadRead.countDown()
                proceed.await(5, TimeUnit.SECONDS)
            }
            try {
                Socket().use { client ->
                    client.connect(InetSocketAddress("127.0.0.1", server.localPort), 2_000)
                    client.soTimeout = 5_000
                    client.greet(server.token)
                    client.getOutputStream().bufferedWriter(Charsets.UTF_8).run {
                        val deadline = System.currentTimeMillis() + 4_000
                        write("_deadline=$deadline\n${LaunchRequest(autoConnectName = "Alice").toPayload()}\n")
                        flush()
                    }
                    assertTrue(payloadRead.await(5, TimeUnit.SECONDS))
                    // Teardown arrives exactly between the payload read and the admission handoff.
                    val closer = thread(isDaemon = true) { server.close() }
                    // Observe the claim itself rather than guessing that shutdown has reached it.
                    assertTrue(shutdownBegan.await(5, TimeUnit.SECONDS))
                    proceed.countDown()
                    closer.join(5_000)
                    assertFalse(closer.isAlive)
                }
                // The worker lost that race, so no window may be registered during teardown.
                assertNull(admission.requests.tryReceive().getOrNull())
            } finally {
                proceed.countDown()
                server.close()
            }
        }
    }

    @Test
    fun `concurrent teardown callers both wait for an accepted reply`() {
        withTempDir { dir ->
            val portFile = File(dir, "single_instance.port")
            val admission = LaunchAdmission(timeoutMillis = 10_000)
            val registered = CountDownLatch(1)
            val release = CountDownLatch(1)
            val server =
                assertNotNull(
                    SingleInstanceHelper.acquireOrDelegate(portFile, logger, LaunchRequest()) { request, budget, id ->
                        val accepted = admission.admit(request, budget, id)
                        registered.countDown()
                        release.await(5, TimeUnit.SECONDS)
                        accepted
                    },
                )
            try {
                val delegated = CompletableDeferred<Boolean>()
                thread(isDaemon = true) {
                    delegated.complete(
                        SingleInstanceHelper.tryDelegateToExisting(
                            portFile,
                            LaunchRequest(autoConnectName = "Alice"),
                            logger,
                        ),
                    )
                }
                val pending = runBlocking { withTimeout(5_000) { admission.requests.receive() } }
                assertTrue(admission.accept(pending) {})
                assertTrue(registered.await(5, TimeUnit.SECONDS))
                // Both teardown callers arrive while the accepted reply is still unwritten.
                val first = thread(isDaemon = true) { server.close() }
                val second = thread(isDaemon = true) { server.close() }
                Thread.sleep(300)
                // The first drains the reply; the second must not report teardown done before it.
                assertTrue(first.isAlive)
                assertTrue(second.isAlive)
                release.countDown()
                first.join(5_000)
                second.join(5_000)
                assertFalse(first.isAlive)
                assertFalse(second.isAlive)
                // The reply was flushed: the caller did not fall back and start a second process.
                assertEquals(true, runBlocking { delegated.await() })
            } finally {
                release.countDown()
                server.close()
            }
        }
    }

    @Test
    fun `a window registered before teardown still gets its acknowledgement`() {
        withTempDir { dir ->
            val portFile = File(dir, "single_instance.port")
            val admission = LaunchAdmission(timeoutMillis = 10_000)
            val registered = CountDownLatch(1)
            val release = CountDownLatch(1)
            val server =
                assertNotNull(
                    SingleInstanceHelper.acquireOrDelegate(portFile, logger, LaunchRequest()) { request, budget, id ->
                        // Hold the worker between its window registration and its "OK" write.
                        val accepted = admission.admit(request, budget, id)
                        registered.countDown()
                        release.await(5, TimeUnit.SECONDS)
                        accepted
                    },
                )
            try {
                val delegated = CompletableDeferred<Boolean>()
                val sender =
                    thread(isDaemon = true) {
                        delegated.complete(
                            SingleInstanceHelper.tryDelegateToExisting(
                                portFile,
                                LaunchRequest(autoConnectName = "Alice"),
                                logger,
                            ),
                        )
                    }
                val pending = runBlocking { withTimeout(5_000) { admission.requests.receive() } }
                assertTrue(admission.accept(pending) {})
                assertTrue(registered.await(5, TimeUnit.SECONDS))
                // Teardown starts while the accepted window's acknowledgement is still unwritten.
                val closer = thread(isDaemon = true) { server.close() }
                Thread.sleep(300)
                release.countDown()
                sender.join(5_000)
                closer.join(5_000)
                // The reply was flushed: the caller did not fall back and start a second process.
                assertEquals(true, runBlocking { delegated.await() })
            } finally {
                release.countDown()
                server.close()
            }
        }
    }

    @Test
    fun `a committed decision stays queryable while its reply drains`() {
        withTempDir { dir ->
            val portFile = File(dir, "single_instance.port")
            val admission = LaunchAdmission(timeoutMillis = 10_000)
            val registered = CountDownLatch(1)
            val release = CountDownLatch(1)
            val server =
                assertNotNull(
                    SingleInstanceHelper.acquireOrDelegate(
                        portFile,
                        logger,
                        request = LaunchRequest(),
                        onBeginShutdown = admission::refuseAll,
                        onQuery = admission::statusOf,
                    ) { request, cutoff, id ->
                        val accepted = admission.admit(request, cutoff, id)
                        if (accepted) {
                            // Hold the "OK" past the caller's own deadline.
                            registered.countDown()
                            release.await(5, TimeUnit.SECONDS)
                        }
                        accepted
                    },
                )
            try {
                val delegated = CompletableDeferred<Boolean>()
                val sender =
                    thread(isDaemon = true) {
                        delegated.complete(
                            SingleInstanceHelper.tryDelegateToExisting(
                                portFile,
                                LaunchRequest(autoConnectName = "Alice"),
                                logger,
                                replyTimeoutMillis = 500,
                            ),
                        )
                    }
                val pending = runBlocking { withTimeout(5_000) { admission.requests.receive() } }
                assertTrue(admission.accept(pending) {})
                assertTrue(registered.await(5, TimeUnit.SECONDS))
                // Teardown starts with the window registered and its "OK" still unwritten.
                val closer = thread(isDaemon = true) { server.close() }
                // The caller's deadline passes and it asks again; the closing listener has already
                // committed the decision, so refusing or hanging up would start a duplicate.
                assertEquals(true, runBlocking { withTimeout(10_000) { delegated.await() } })
                assertTrue(closer.isAlive)
                sender.join(5_000)
                assertFalse(sender.isAlive)
                release.countDown()
                closer.join(5_000)
                assertFalse(closer.isAlive)
                assertFalse(portFile.exists())
                assertNull(admission.requests.tryReceive().getOrNull())
            } finally {
                release.countDown()
                server.close()
            }
        }
    }

    @Test
    fun `two simultaneous cold starts publish exactly one endpoint`() {
        withTempDir { dir ->
            val portFile = File(dir, "single_instance.port")
            val received = LinkedBlockingQueue<LaunchRequest>()
            val start = CountDownLatch(1)
            val listeners = arrayOfNulls<SingleInstanceListener>(2)
            val delegated = arrayOfNulls<Boolean>(2)
            val threads =
                (0 until 2).map { index ->
                    thread(isDaemon = true) {
                        start.await(5, TimeUnit.SECONDS)
                        val request = LaunchRequest(autoConnectName = "Cold$index")
                        val listener =
                            SingleInstanceHelper.acquireOrDelegate(
                                portFile,
                                logger,
                                request,
                                onLaunchReceived = { forwarded, _, _ ->
                                    received.offer(forwarded)
                                    true
                                },
                            )
                        listeners[index] = listener
                        delegated[index] = listener == null
                    }
                }
            start.countDown()
            threads.forEach {
                it.join(10_000)
                assertFalse(it.isAlive)
            }
            // From an empty endpoint file, both processes may see no owner; exactly one must win
            // and publish before releasing the lock, so the other can delegate to it instead.
            assertEquals(1, listeners.count { it != null }, "exactly one process must own the endpoint")
            assertEquals(1, delegated.count { it == true }, "the other launch must delegate")
            val primary = assertNotNull(listeners.filterNotNull().single())
            try {
                assertEquals(endpointOf(primary), portFile.readText().trim())
                // The losing launch did not initialize a second instance; its request reached the winner.
                val forwarded = received.poll(5, TimeUnit.SECONDS)
                assertNotNull(forwarded)
                assertTrue(forwarded.autoConnectName?.startsWith("Cold") == true)
            } finally {
                primary.close()
            }
            assertFalse(portFile.exists())
        }
    }

    @Test
    fun `a launch whose cutoff passes before admission is never queued or registered`() {
        withTempDir { dir ->
            val portFile = File(dir, "single_instance.port")
            val admission = LaunchAdmission(timeoutMillis = 10_000)
            val paused = CountDownLatch(1)
            val resume = CountDownLatch(1)
            val cutoffSeen = AtomicLong()
            val registered = mutableListOf<LaunchRequest>()
            val server =
                assertNotNull(
                    SingleInstanceHelper.acquireOrDelegate(portFile, logger, LaunchRequest()) { request, cutoff, id ->
                        // Stall exactly between the listener computing its cutoff and admission,
                        // which is where the sender's confirmation can already have been answered NO.
                        cutoffSeen.set(cutoff)
                        paused.countDown()
                        resume.await(5, TimeUnit.SECONDS)
                        admission.admit(request, cutoff, id)
                    },
                )
            try {
                val delegated = CompletableDeferred<Boolean>()
                val sender =
                    thread(isDaemon = true) {
                        delegated.complete(
                            SingleInstanceHelper.tryDelegateToExisting(
                                portFile,
                                LaunchRequest(autoConnectName = "Alice"),
                                logger,
                                replyTimeoutMillis = 1_000,
                            ),
                        )
                    }
                assertTrue(paused.await(5, TimeUnit.SECONDS))
                // The held reply misses the caller's deadline and the confirmation answers NO once the
                // cutoff passes, so the caller falls back to its own process.
                assertEquals(false, runBlocking { withTimeout(5_000) { delegated.await() } })
                sender.join(5_000)
                assertFalse(sender.isAlive)
                resume.countDown()
                // The worker resumed after that cutoff: the absolute cutoff refuses it under the
                // admission lock instead of starting a fresh ten-second budget.
                Thread.sleep(300)
                assertNull(admission.requests.tryReceive().getOrNull())
                val expired = PendingLaunch(LaunchRequest(autoConnectName = "Alice"), cutoffSeen.get())
                assertFalse(admission.accept(expired) { registered.add(expired.request) })
                assertTrue(registered.isEmpty())
            } finally {
                resume.countDown()
                server.close()
            }
        }
    }

    @Test
    fun `confirmation keeps polling after a query ends or times out`() {
        withTempDir { dir ->
            val portFile = File(dir, "single_instance.port")
            val admission = LaunchAdmission(timeoutMillis = 10_000)
            val registered = CountDownLatch(1)
            val launchReplyHeld = CountDownLatch(1)
            val queryAttempts = AtomicInteger()
            val server =
                assertNotNull(
                    SingleInstanceHelper.acquireOrDelegate(
                        portFile,
                        logger,
                        request = LaunchRequest(),
                        onQuery = { id ->
                            when (queryAttempts.incrementAndGet()) {
                                // The query socket ends without a reply (the sender reads EOF).
                                1 -> {
                                    error("query socket closed without a reply")
                                }

                                // The query outlives its read timeout before it can answer.
                                2 -> {
                                    Thread.sleep(700)
                                    admission.statusOf(id)
                                }

                                else -> {
                                    admission.statusOf(id)
                                }
                            }
                        },
                    ) { request, cutoff, id ->
                        val accepted = admission.admit(request, cutoff, id)
                        if (accepted) {
                            registered.countDown()
                            launchReplyHeld.await(5, TimeUnit.SECONDS)
                        }
                        accepted
                    },
                )
            try {
                thread(isDaemon = true) {
                    val pending = runBlocking { withTimeout(5_000) { admission.requests.receive() } }
                    admission.accept(pending) {}
                }
                val delegated = CompletableDeferred<Boolean>()
                val sender =
                    thread(isDaemon = true) {
                        delegated.complete(
                            SingleInstanceHelper.tryDelegateToExisting(
                                portFile,
                                LaunchRequest(autoConnectName = "Alice"),
                                logger,
                                replyTimeoutMillis = 500,
                            ),
                        )
                    }
                assertTrue(registered.await(5, TimeUnit.SECONDS))
                // Neither EOF nor a timeout proves the primary is gone: it already holds the window,
                // so confirmation must keep polling until the later query answers OK.
                assertEquals(true, runBlocking { withTimeout(10_000) { delegated.await() } })
                sender.join(5_000)
                assertTrue(queryAttempts.get() >= 3, "confirmation stopped after ${queryAttempts.get()} queries")
                assertNull(admission.requests.tryReceive().getOrNull())
            } finally {
                launchReplyHeld.countDown()
                server.close()
            }
        }
    }

    @Test
    fun `a peer that never answers confirmation ends unknown without reopening the launch locally`() {
        withTempDir { dir ->
            val portFile = File(dir, "single_instance.port")
            ServerSocket(0, 50, InetAddress.getByName("127.0.0.1")).use { primary ->
                val token = "primary"
                val published = "${primary.localPort}:$token"
                portFile.writeText(published)
                val launchRead = CountDownLatch(1)
                val release = CountDownLatch(1)
                val queries = AtomicInteger()
                thread(isDaemon = true) {
                    while (true) {
                        val client = runCatching { primary.accept() }.getOrNull() ?: break
                        thread(isDaemon = true) {
                            client.use {
                                runCatching {
                                    val input = it.getInputStream().bufferedReader(Charsets.UTF_8)
                                    val output = it.getOutputStream()
                                    if (input.readLine() != "_hello=$token") return@use
                                    output.write("WARLOCK:$token\n".toByteArray(Charsets.UTF_8))
                                    output.flush()
                                    val line = input.readLine() ?: return@use
                                    if (line.startsWith("_query=")) {
                                        queries.incrementAndGet()
                                    } else {
                                        // The full launch arrives and is never answered.
                                        if (input.readLine() == null) return@use
                                        launchRead.countDown()
                                    }
                                    // Reachable and silent: neither the launch nor its confirmations reply.
                                    release.await(5, TimeUnit.SECONDS)
                                }
                            }
                        }
                    }
                }
                var worker: Thread? = null
                try {
                    // Delegation must give up within its 300ms launch + 500ms confirmation budget.
                    // Running it off-thread keeps a deadline regression from hanging the test instead.
                    val outcome = AtomicReference<SingleInstanceListener?>()
                    val refused = AtomicBoolean(false)
                    val completed = CountDownLatch(1)
                    val started = System.nanoTime()
                    worker =
                        thread(isDaemon = true) {
                            outcome.set(
                                SingleInstanceHelper.acquireOrDelegate(
                                    portFile,
                                    logger,
                                    LaunchRequest(autoConnectName = "Alice"),
                                    replyTimeoutMillis = 300,
                                    confirmTimeoutMillis = 500,
                                    onRefused = { refused.set(true) },
                                ) { _, _, _ -> true },
                            )
                            completed.countDown()
                        }
                    val elapsed = { TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started) }
                    assertTrue(completed.await(2, TimeUnit.SECONDS), "delegation took over ${elapsed()}ms")
                    assertNull(outcome.get())
                    // Unknown, not refused: a refusal would send Main.kt on to start locally.
                    assertFalse(refused.get())
                    assertTrue(launchRead.await(5, TimeUnit.SECONDS))
                    assertTrue(queries.get() >= 1, "confirmation never queried the silent peer")
                    assertTrue(elapsed() < 2_000, "delegation took ${elapsed()}ms")
                    // Unknown after submission: the launch may already own a window, so keep the
                    // endpoint and never replay it locally.
                    assertEquals(published, portFile.readText())
                } finally {
                    release.countDown()
                    // A regressed deadline must not outlive the test: closing the peer ends its poll.
                    primary.close()
                    worker?.join(5_000)
                }
            }
        }
    }

    @Test
    fun `a confirmation handshake failure keeps a committed launch's endpoint`() {
        withTempDir { dir ->
            val portFile = File(dir, "single_instance.port")
            ServerSocket(0, 50, InetAddress.getByName("127.0.0.1")).use { primary ->
                val token = "primary"
                val published = "${primary.localPort}:$token"
                portFile.writeText(published)
                val committed = LinkedBlockingQueue<String>()
                val queried = LinkedBlockingQueue<String>()
                val connections = AtomicInteger()
                thread(isDaemon = true) {
                    while (true) {
                        val client = runCatching { primary.accept() }.getOrNull() ?: break
                        thread(isDaemon = true) {
                            client.use {
                                val input = it.getInputStream().bufferedReader(Charsets.UTF_8)
                                val output = it.getOutputStream()
                                val connection = connections.incrementAndGet()
                                // The first confirmation dies during its handshake.
                                if (connection == 2) return@use
                                if (input.readLine() != "_hello=$token") return@use
                                output.write("WARLOCK:$token\n".toByteArray(Charsets.UTF_8))
                                output.flush()
                                if (connection == 1) {
                                    // The whole launch arrives, but its "OK" misses the caller's deadline.
                                    val header = input.readLine() ?: return@use
                                    input.readLine() ?: return@use
                                    committed.offer(header.split('&').first { it.startsWith("id=") }.removePrefix("id="))
                                    Thread.sleep(1_000)
                                    return@use
                                }
                                val id =
                                    input.readLine()?.removePrefix("_query=")?.substringBefore('&') ?: return@use
                                queried.offer(id)
                                // Only the committed launch's own id proves its window is on screen.
                                val reply = if (id == committed.peek()) "OK\n" else "NO\n"
                                output.write(reply.toByteArray(Charsets.UTF_8))
                                output.flush()
                            }
                        }
                    }
                }
                assertTrue(
                    SingleInstanceHelper.tryDelegateToExisting(
                        portFile,
                        LaunchRequest(autoConnectName = "Alice"),
                        logger,
                        replyTimeoutMillis = 300,
                    ),
                )
                // The launch was delivered and committed; only then did its reply and a handshake drop out.
                assertEquals(listOf(assertNotNull(committed.poll(5, TimeUnit.SECONDS))), queried.toList())
                assertEquals(published, portFile.readText())
                assertEquals(3, connections.get())
            }
        }
    }

    @Test
    fun `a launch whose listener closes after registration is not replayed locally`() {
        withTempDir { dir ->
            val portFile = File(dir, "single_instance.port")
            ServerSocket(0, 50, InetAddress.getByName("127.0.0.1")).use { primary ->
                val token = "primary"
                val published = "${primary.localPort}:$token"
                portFile.writeText(published)
                val registered = CountDownLatch(1)
                thread(isDaemon = true) {
                    val client = runCatching { primary.accept() }.getOrNull() ?: return@thread
                    client.use {
                        runCatching {
                            val input = it.getInputStream().bufferedReader(Charsets.UTF_8)
                            val output = it.getOutputStream()
                            if (input.readLine() != "_hello=$token") return@use
                            output.write("WARLOCK:$token\n".toByteArray(Charsets.UTF_8))
                            output.flush()
                            // The window is registered, then the listener goes away without its "OK".
                            if (input.readLine()?.startsWith("_deadline=") != true) return@use
                            if (input.readLine() == null) return@use
                            registered.countDown()
                            primary.close()
                        }
                    }
                }
                val endpoint =
                    SingleInstanceHelper.acquireOrDelegate(portFile, logger, LaunchRequest(autoConnectName = "Alice")) { _, _, _ ->
                        true
                    }
                try {
                    // The launch was delivered; without its reply, replaying it would open a second window.
                    assertNull(endpoint)
                    assertTrue(registered.await(5, TimeUnit.SECONDS))
                    assertEquals(published, portFile.readText())
                } finally {
                    endpoint?.close()
                }
            }
        }
    }

    @Test
    fun `a probe that times out locally is a refusal, not a stale endpoint`() {
        withTempDir { dir ->
            val portFile = File(dir, "single_instance.port")
            // A peer that accepts but never proves ownership: that is our own deadline, not its loss.
            ServerSocket(0, 50, InetAddress.getByName("127.0.0.1")).use { primary ->
                val published = "${primary.localPort}:primary"
                portFile.writeText(published)
                thread(isDaemon = true) {
                    val client = runCatching { primary.accept() }.getOrNull() ?: return@thread
                    client.use {
                        it.getInputStream().bufferedReader(Charsets.UTF_8).readLine()
                        Thread.sleep(2_000)
                    }
                }
                assertFalse(
                    SingleInstanceHelper.tryDelegateToExisting(
                        portFile,
                        LaunchRequest(autoConnectName = "Alice"),
                        logger,
                        replyTimeoutMillis = 200,
                    ),
                )
                // Falling back to a stale cleanup here would let a second primary publish over this one.
                assertEquals(published, portFile.readText())
            }
        }
    }

    @Test
    fun `a verified peer that stops reading cannot hold a launch past its deadline`() {
        withTempDir { dir ->
            val portFile = File(dir, "single_instance.port")
            ServerSocket(0, 50, InetAddress.getByName("127.0.0.1")).use { primary ->
                val token = "primary"
                val published = "${primary.localPort}:$token"
                portFile.writeText(published)
                val prefixReceived = CountDownLatch(1)
                val delegateReturned = CountDownLatch(1)
                val peerClosedBeforeReturn = AtomicBoolean(false)
                // Fails the test's timing bound instead of hanging if the write never blocks.
                thread(isDaemon = true) {
                    Thread.sleep(3_000)
                    runCatching { primary.close() }
                }
                thread(isDaemon = true) {
                    val client = runCatching { primary.accept() }.getOrNull() ?: return@thread
                    // A small receive buffer, and a payload far larger than it, keep the rest of the
                    // payload blocked in the socket once the peer stops reading.
                    client.receiveBufferSize = 4_096
                    client.use {
                        val input = it.getInputStream()
                        val output = it.getOutputStream()
                        // Read the handshake one byte at a time so no read-ahead swallows the payload.
                        if (readAsciiLine(input) != "_hello=$token") return@use
                        output.write("WARLOCK:$token\n".toByteArray(Charsets.UTF_8))
                        output.flush()
                        if (readAsciiLine(input)?.startsWith("_deadline=") != true) return@use
                        // Ownership is proven and a payload prefix arrives, so the sender really is
                        // inside its handshake-and-deliver exchange; then reading stops for good.
                        if (input.read() == -1) return@use
                        prefixReceived.countDown()
                        // Stay open without reading until the caller has returned: closing sooner
                        // would let it blame the peer instead of its own deadline.
                        if (!delegateReturned.await(5, TimeUnit.SECONDS)) peerClosedBeforeReturn.set(true)
                    }
                }
                val request = LaunchRequest(autoConnectName = "A".repeat(8 * 1024 * 1024))
                val started = System.nanoTime()
                val delegated = SingleInstanceHelper.tryDelegateToExisting(portFile, request, logger, replyTimeoutMillis = 300)
                val elapsed = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started)
                delegateReturned.countDown()
                assertFalse(delegated)
                assertTrue(prefixReceived.await(2, TimeUnit.SECONDS), "payload prefix never reached the verified peer")
                assertTrue(elapsed < 2_000, "delegation took ${elapsed}ms")
                assertFalse(peerClosedBeforeReturn.get(), "the peer socket closed before the caller returned")
                // The verified primary was never proven stale, so its endpoint stays published.
                assertEquals(published, portFile.readText())
            }
        }
    }

    @Test
    fun `a handshake write cut off by the deadline keeps the live primary's endpoint`() {
        withTempDir { dir ->
            val portFile = File(dir, "single_instance.port")
            ServerSocket(0, 50, InetAddress.getByName("127.0.0.1")).use { primary ->
                // Shrink the receive window before the connection exists, then hand over a
                // handshake larger than any sender buffer: the ownership line stays blocked.
                primary.receiveBufferSize = 4_096
                val token = "t".repeat(16 * 1024 * 1024)
                val helloBytes = "_hello=$token\n".length.toLong()
                val published = "${primary.localPort}:$token"
                portFile.writeText(published)
                val accepted = CountDownLatch(1)
                val delegateReturned = CountDownLatch(1)
                val peerDone = CountDownLatch(1)
                val peerClosedBeforeReturn = AtomicBoolean(false)
                val written = AtomicLong()
                thread(isDaemon = true) {
                    Thread.sleep(3_000)
                    runCatching { primary.close() }
                }
                thread(isDaemon = true) {
                    try {
                        val client = runCatching { primary.accept() }.getOrNull() ?: return@thread
                        client.receiveBufferSize = 4_096
                        accepted.countDown()
                        client.use {
                            // A live primary that simply never consumes the handshake: the sender's
                            // own deadline is what aborts the write.
                            if (!delegateReturned.await(5, TimeUnit.SECONDS)) peerClosedBeforeReturn.set(true)
                            val buffer = ByteArray(64 * 1024)
                            while (true) {
                                val read = runCatching { it.getInputStream().read(buffer) }.getOrDefault(-1)
                                if (read < 0) break
                                written.addAndGet(read.toLong())
                            }
                        }
                    } finally {
                        peerDone.countDown()
                    }
                }
                val started = System.nanoTime()
                val delegated =
                    SingleInstanceHelper.tryDelegateToExisting(
                        portFile,
                        LaunchRequest(autoConnectName = "Alice"),
                        logger,
                        replyTimeoutMillis = 300,
                    )
                val elapsed = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started)
                delegateReturned.countDown()
                assertTrue(accepted.await(2, TimeUnit.SECONDS))
                assertFalse(delegated)
                assertTrue(elapsed < 2_000, "delegation took ${elapsed}ms")
                assertFalse(peerClosedBeforeReturn.get(), "the peer socket closed before the caller returned")
                // Draining the aborted write proves the deadline interrupted it mid-line.
                assertTrue(peerDone.await(5, TimeUnit.SECONDS))
                assertTrue(written.get() in 1 until helloBytes, "the handshake write completed: ${written.get()} bytes")
                // The socket exception a watchdog close raises says nothing about the peer: the
                // interrupted handshake must not retire a live primary's endpoint.
                assertEquals(published, portFile.readText())
            }
        }
    }

    @Test
    fun `a truncated confirmation reply is not a refusal`() {
        withTempDir { dir ->
            val portFile = File(dir, "single_instance.port")
            // A primary that closes the launch socket without replying, then writes part of a line
            // before closing each confirmation: only a complete frame may decide the launch.
            ServerSocket(0, 50, InetAddress.getByName("127.0.0.1")).use { primary ->
                val token = "primary"
                portFile.writeText("${primary.localPort}:$token")
                val queries = AtomicInteger()
                thread(isDaemon = true) {
                    while (true) {
                        val client = runCatching { primary.accept() }.getOrNull() ?: break
                        thread(isDaemon = true) {
                            client.use {
                                val input = it.getInputStream().bufferedReader(Charsets.UTF_8)
                                val output = it.getOutputStream()
                                if (input.readLine() != "_hello=$token") return@use
                                output.write("WARLOCK:$token\n".toByteArray(Charsets.UTF_8))
                                output.flush()
                                val line = input.readLine() ?: return@use
                                if (!line.startsWith("_query=")) return@use
                                val reply =
                                    when (queries.incrementAndGet()) {
                                        1 -> "N"
                                        2 -> "NO"
                                        else -> "OK\n"
                                    }
                                output.write(reply.toByteArray(Charsets.UTF_8))
                                output.flush()
                            }
                        }
                    }
                }
                val request = LaunchRequest(autoConnectName = "Alice")
                assertTrue(
                    SingleInstanceHelper.tryDelegateToExisting(portFile, request, logger, replyTimeoutMillis = 200),
                )
                // Both truncated replies were ambiguous, so confirmation asked again before the
                // complete "OK" that proves the window is on screen.
                assertEquals(3, queries.get())
            }
        }
    }

    @Test
    fun `an unrecognized confirmation reply is ambiguous and a later OK still delegates`() {
        withTempDir { dir ->
            val portFile = File(dir, "single_instance.port")
            // A primary that closes the launch socket without replying (ambiguous), then answers the
            // first confirmation with an unknown complete frame before confirming the second.
            ServerSocket(0, 50, InetAddress.getByName("127.0.0.1")).use { primary ->
                val token = "primary"
                portFile.writeText("${primary.localPort}:$token")
                val queries = AtomicInteger()
                thread(isDaemon = true) {
                    while (true) {
                        val client = runCatching { primary.accept() }.getOrNull() ?: break
                        thread(isDaemon = true) {
                            client.use {
                                val input = it.getInputStream().bufferedReader(Charsets.UTF_8)
                                val output = it.getOutputStream()
                                if (input.readLine() != "_hello=$token") return@use
                                output.write("WARLOCK:$token\n".toByteArray(Charsets.UTF_8))
                                output.flush()
                                val line = input.readLine() ?: return@use
                                if (!line.startsWith("_query=")) return@use
                                val reply = if (queries.incrementAndGet() == 1) "NOPE\n" else "OK\n"
                                output.write(reply.toByteArray(Charsets.UTF_8))
                                output.flush()
                            }
                        }
                    }
                }
                val request = LaunchRequest(autoConnectName = "Alice")
                assertTrue(
                    SingleInstanceHelper.tryDelegateToExisting(portFile, request, logger, replyTimeoutMillis = 200),
                )
                // "NOPE" could not prove the window was missing, so confirmation asked again
                // instead of deleting the live endpoint and starting a duplicate instance.
                assertEquals(2, queries.get())
            }
        }
    }

    @Test
    fun `expiry is observed before the decision so a window registered meanwhile still confirms`() {
        withTempDir { dir ->
            val portFile = File(dir, "single_instance.port")
            val admission = LaunchAdmission(timeoutMillis = 10_000)
            val staleRead = CountDownLatch(1)
            val registered = CountDownLatch(1)
            val cutoff = System.currentTimeMillis() + 2_000
            val server =
                assertNotNull(
                    SingleInstanceHelper.acquireOrDelegate(
                        portFile,
                        logger,
                        request = LaunchRequest(),
                        onQuery = { id ->
                            // The decision is read while undecided; then the window registers and the
                            // caller's cutoff passes before that stale answer is returned.
                            val stale = admission.statusOf(id)
                            staleRead.countDown()
                            registered.await(5, TimeUnit.SECONDS)
                            while (System.currentTimeMillis() <= cutoff) Thread.sleep(10)
                            stale
                        },
                    ) { _, _, _ -> true },
                )
            try {
                val sender = thread(isDaemon = true) { admission.admit(LaunchRequest(), id = "launch-1") }
                val pending = runBlocking { withTimeout(5_000) { admission.requests.receive() } }
                val answers = CompletableDeferred<String?>()
                thread(isDaemon = true) { answers.complete(query(server.localPort, "launch-1", cutoff, server.token)) }
                assertTrue(staleRead.await(5, TimeUnit.SECONDS))
                // The window registers after the stale read, before the launch's own cutoff.
                assertTrue(admission.accept(pending) {})
                registered.countDown()
                // Answering "NO" here would have used a decision read before that registration.
                assertEquals("PENDING", runBlocking { withTimeout(10_000) { answers.await() } })
                // Observed after the cutoff, the decision is final: the window already exists.
                assertEquals("OK", query(server.localPort, "launch-1", cutoff, server.token))
                sender.join(5_000)
                assertFalse(sender.isAlive)
            } finally {
                registered.countDown()
                server.close()
            }
        }
    }

    @Test
    fun `a reply trickled past its deadline enters confirmation instead of extending the wait`() {
        withTempDir { dir ->
            val portFile = File(dir, "single_instance.port")
            // A primary that trickles an unfinished launch reply one byte per 200ms: every read
            // succeeds, so only an absolute deadline can end the caller's wait.
            ServerSocket(0, 50, InetAddress.getByName("127.0.0.1")).use { primary ->
                val token = "primary"
                portFile.writeText("${primary.localPort}:$token")
                val queries = AtomicInteger()
                thread(isDaemon = true) {
                    while (true) {
                        val client = runCatching { primary.accept() }.getOrNull() ?: break
                        thread(isDaemon = true) {
                            client.use {
                                runCatching {
                                    val input = it.getInputStream().bufferedReader(Charsets.UTF_8)
                                    val output = it.getOutputStream()
                                    if (input.readLine() != "_hello=$token") return@use
                                    output.write("WARLOCK:$token\n".toByteArray(Charsets.UTF_8))
                                    output.flush()
                                    val line = input.readLine() ?: return@use
                                    if (line.startsWith("_query=")) {
                                        queries.incrementAndGet()
                                        output.write("OK\n".toByteArray(Charsets.UTF_8))
                                        output.flush()
                                    } else {
                                        "OK".forEach { ch ->
                                            Thread.sleep(200)
                                            output.write(ch.code)
                                            output.flush()
                                        }
                                        // Never completed: the frame stays open until the socket closes.
                                        Thread.sleep(2_000)
                                    }
                                }
                            }
                        }
                    }
                }
                val request = LaunchRequest(autoConnectName = "Alice")
                val started = System.nanoTime()
                assertTrue(SingleInstanceHelper.tryDelegateToExisting(portFile, request, logger, replyTimeoutMillis = 300))
                val elapsed = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started)
                // The probe gave up at its 300ms deadline, not after the last trickled byte.
                assertTrue(elapsed < 600, "delegation took ${elapsed}ms")
                // Missing the deadline is not a refusal: the caller confirmed instead of falling back.
                assertEquals(1, queries.get())
            }
        }
    }

    @Test
    fun `a confirmation admitted during teardown still gets its acknowledgement`() {
        withTempDir { dir ->
            val portFile = File(dir, "single_instance.port")
            val admission = LaunchAdmission(timeoutMillis = 10_000)
            val heldLaunchArrived = CountDownLatch(1)
            val shutdownBegan = CountDownLatch(1)
            val launchReplyHeld = CountDownLatch(1)
            val queryArrived = CountDownLatch(1)
            val releaseQuery = CountDownLatch(1)
            val server =
                assertNotNull(
                    SingleInstanceHelper.acquireOrDelegate(
                        portFile,
                        logger,
                        request = LaunchRequest(),
                        onBeginShutdown = { shutdownBegan.countDown() },
                        onQuery = { id ->
                            queryArrived.countDown()
                            releaseQuery.await(5, TimeUnit.SECONDS)
                            admission.statusOf(id)
                        },
                    ) { _, cutoff, id ->
                        if (id == "held") {
                            // The reply is held between its admission and its "OK" write.
                            heldLaunchArrived.countDown()
                            launchReplyHeld.await(5, TimeUnit.SECONDS)
                            true
                        } else {
                            admission.admit(LaunchRequest(), cutoff, id)
                        }
                    },
                )
            val heldClient = Socket()
            val lateClient = Socket()
            try {
                // A committed decision the later confirmation asks about.
                val sender = thread(isDaemon = true) { admission.admit(LaunchRequest(), id = "launch-1") }
                val pending = runBlocking { withTimeout(5_000) { admission.requests.receive() } }
                assertTrue(admission.accept(pending) {})
                sender.join(5_000)
                // A launch worker whose "OK" is still unwritten when teardown begins.
                heldClient.connect(InetSocketAddress("127.0.0.1", server.localPort), 2_000)
                heldClient.soTimeout = 5_000
                heldClient.greet(server.token)
                heldClient.getOutputStream().bufferedWriter(Charsets.UTF_8).run {
                    val deadline = System.currentTimeMillis() + 9_000
                    write("_deadline=$deadline&id=held\n${LaunchRequest().toPayload()}\n")
                    flush()
                }
                assertTrue(heldLaunchArrived.await(5, TimeUnit.SECONDS))
                val closer = thread(isDaemon = true) { server.close() }
                assertTrue(shutdownBegan.await(5, TimeUnit.SECONDS))
                // Accepted after shutdown's initial claim and stalled mid-header: teardown must hang
                // it up rather than wait out its read cutoff before joining its worker.
                lateClient.connect(InetSocketAddress("127.0.0.1", server.localPort), 2_000)
                lateClient.soTimeout = 5_000
                lateClient.getOutputStream().write("_hello=slow".toByteArray(Charsets.UTF_8))
                lateClient.getOutputStream().flush()
                // The confirmation is accepted while the drain still waits on the held reply.
                val answer = CompletableDeferred<String?>()
                thread(
                    isDaemon = true,
                ) { answer.complete(query(server.localPort, "launch-1", System.currentTimeMillis() + 9_000, server.token)) }
                assertTrue(queryArrived.await(5, TimeUnit.SECONDS))
                // Finishing the original reply worker must not end teardown: the confirmation it
                // admitted still owes a committed "OK" and must not have its socket cut off.
                launchReplyHeld.countDown()
                Thread.sleep(500)
                assertTrue(closer.isAlive, "teardown returned before the later confirmation replied")
                releaseQuery.countDown()
                assertEquals("OK", runBlocking { withTimeout(10_000) { answer.await() } })
                closer.join(5_000)
                assertFalse(closer.isAlive)
                // The stalled late reader was hung up by teardown, not left to its own timeout.
                val lateRead = runCatching { lateClient.getInputStream().read() }
                assertTrue(lateRead.isFailure || lateRead.getOrNull() == -1)
                assertFalse(portFile.exists())
            } finally {
                launchReplyHeld.countDown()
                releaseQuery.countDown()
                heldClient.close()
                lateClient.close()
                server.close()
            }
        }
    }

    @Test
    fun `a lone launch axis keeps the platform placement on the other one`() {
        val platform = WindowPosition(7.dp, 11.dp)
        // Both single-axis cases, with no saved bounds to fill the missing coordinate.
        assertEquals(WindowPosition(100.dp, 11.dp), WindowBounds(positionX = 100).withPlatformAxis(platform))
        assertEquals(WindowPosition(7.dp, 100.dp), WindowBounds(positionY = 100).withPlatformAxis(platform))
        // No platform position yet, or a position with no axis: nothing to apply, never Unspecified.
        assertNull(WindowBounds(positionX = 100).withPlatformAxis(WindowPosition.PlatformDefault))
    }

    private fun query(
        port: Int,
        id: String,
        cutoff: Long,
        token: String,
    ): String? =
        Socket().use { client ->
            client.connect(InetSocketAddress("127.0.0.1", port), 2_000)
            client.soTimeout = 5_000
            client.greet(token)
            client
                .getOutputStream()
                .bufferedWriter(Charsets.UTF_8)
                .apply {
                    write("_query=$id&deadline=$cutoff\n")
                }.flush()
            client.getInputStream().bufferedReader(Charsets.UTF_8).readLine()
        }

    /** Prove the endpoint's ownership before submitting anything, as every client exchange does. */
    private fun Socket.greet(token: String) {
        getOutputStream().bufferedWriter(Charsets.UTF_8).run {
            write("_hello=$token\n")
            flush()
        }
        assertEquals("WARLOCK:$token", getInputStream().bufferedReader(Charsets.UTF_8).readLine())
    }

    private fun endpointOf(listener: SingleInstanceListener) = "${listener.localPort}:${listener.token}"

    /** Read one ASCII line without read-ahead, so a payload that follows stays in the socket. */
    private fun readAsciiLine(input: InputStream): String? {
        val line = StringBuilder()
        while (true) {
            val next = input.read()
            if (next == -1) return null
            if (next == '\n'.code) return line.toString()
            if (next != '\r'.code) line.append(next.toChar())
        }
    }

    private fun withTempDir(block: (File) -> Unit) {
        val dir = Files.createTempDirectory("warlock-single-instance").toFile()
        try {
            block(dir)
        } finally {
            dir.deleteRecursively()
        }
    }
}
