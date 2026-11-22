import io.ktor.network.selector.SelectInterest
import io.ktor.network.selector.Selectable
import io.ktor.network.selector.SelectorManager
import io.ktor.network.sockets.InetSocketAddress
import io.ktor.network.sockets.aSocket
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import warlockfe.warlock3.core.sge.SgeSettings
import warlockfe.warlock3.wrayth.network.NetworkSocket
import warlockfe.warlock3.wrayth.network.SgeClientImpl
import java.io.DataInputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.nio.channels.ClosedSelectorException
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

/**
 * A selector owns a thread and native descriptors, so who closes it matters: a client or socket
 * that was handed a shared one must leave it alone, and one that made its own must not leak it.
 *
 * Ktor 3.6.1's `SelectorManager` exposes no `isClosed` and does not cancel a `Job` on close (its
 * context is only the dispatcher plus a name), so closure is observed the way the rest of Ktor
 * observes it: a selector that is closed throws [ClosedSelectorException] on the next select,
 * while a live one still opens sockets.
 */
class SelectorOwnershipTests {
    @Test
    fun ownedSgeSelectorManagerIsClosedByClose() {
        runBlocking {
            val client = SgeClientImpl(Dispatchers.IO)
            val selector = client.selectorManager
            // An ephemeral listener with no pending peers. Binding a loopback address does not consult
            // the selector, but accepting has to; that makes the expected failure the selector being
            // closed rather than the OS refusing a connection before Ktor ever selects.
            val server = aSocket(selector).tcp().bind("127.0.0.1", 0)
            try {
                client.close()

                val error =
                    runCatching {
                        withTimeout(5.seconds) { server.accept() }
                    }.exceptionOrNull()
                assertIs<ClosedSelectorException>(error)
            } finally {
                // Independent of the fix: if close() failed to release the owned selector, the test
                // must still not leak its thread and descriptors. Closing an already closed selector
                // is harmless for the test's purposes.
                runCatching { client.close() }
                runCatching { selector.close() }
                runCatching { server.close() }
            }
        }
    }

    @Test
    fun injectedSgeSelectorManagerIsUsedByAndOutlivesTheClient() =
        runBlocking {
            val shared = RecordingSelectorManager()
            val server =
                loopbackServer { socket ->
                    socket.soTimeout = 5_000
                    // The SGE handshake: "K\n" in, a 32-byte password hash out. Answer only once the
                    // client's selector has actually waited for READ: a loopback connect, an
                    // already-buffered reply and EOF can all complete without a single select(), so
                    // replying earlier would make "the injected selector was used" flaky.
                    DataInputStream(socket.getInputStream()).readFully(ByteArray(2))
                    withTimeout(5.seconds) { shared.readAwaited.await() }
                    socket.getOutputStream().write(ByteArray(32))
                    socket.getOutputStream().flush()
                }
            try {
                val client = SgeClientImpl(Dispatchers.IO, shared)
                try {
                    // Not a private copy quietly replacing the one it was handed.
                    assertSame(shared, client.selectorManager)
                    assertTrue(
                        withTimeout(5.seconds) {
                            client.connect(
                                SgeSettings("127.0.0.1", server.port, ByteArray(0), secure = false),
                            )
                        },
                    )
                } finally {
                    client.close()
                }

                assertTrue(shared.selects > 0, "the SGE client never used the injected selector")
                assertUsable(shared)
            } finally {
                // The peer's blocking reads are interrupted by closing its end, and the worker is
                // joined; cancelling the coroutine alone would leave it on a live Java socket.
                server.close()
                shared.close()
            }
        }

    @Test
    fun injectedSelectorManagerIsUsedByAndOutlivesTheNetworkSocket() =
        runBlocking {
            val shared = RecordingSelectorManager()
            val server =
                loopbackServer { socket ->
                    socket.soTimeout = 5_000
                    val reader = socket.getInputStream().bufferedReader(Charsets.ISO_8859_1)
                    val line = reader.readLine()
                    // Reply only after the socket's selector has waited for READ, so the echo
                    // cannot arrive before any select() has been made through the injected selector.
                    withTimeout(5.seconds) { shared.readAwaited.await() }
                    socket.getOutputStream().write("$line\r\n".toByteArray(Charsets.ISO_8859_1))
                    socket.getOutputStream().flush()
                }
            try {
                val socket = NetworkSocket(Dispatchers.IO, shared)
                try {
                    withTimeout(5.seconds) { socket.connect("127.0.0.1", server.port) }
                    withTimeout(5.seconds) { socket.write("pong\r\n") }
                    assertEquals("pong", withTimeout(5.seconds) { socket.readLine() })
                } finally {
                    socket.close()
                }

                assertTrue(shared.selects > 0, "the socket never used the injected selector")
                assertUsable(shared)
            } finally {
                server.close()
                shared.close()
            }
        }

    private suspend fun assertUsable(selector: RecordingSelectorManager) {
        val server = aSocket(selector).tcp().bind("127.0.0.1", 0)
        try {
            val port = (server.localAddress as InetSocketAddress).port
            coroutineScope {
                // Accept is the operation that has to go through the selector. A loopback connect
                // can complete synchronously without ever consulting it, so a connect alone would
                // pass even with a closed selector; waiting for ACCEPT interest and then making one
                // is what proves the selector still handles I/O.
                val accepted = async { withTimeout(5.seconds) { server.accept().close() } }
                withTimeout(5.seconds) { selector.acceptAwaited.await() }
                withTimeout(5.seconds) {
                    aSocket(selector).tcp().connect("127.0.0.1", port).close()
                }
                accepted.await()
            }
        } finally {
            server.close()
        }
    }
}

/**
 * A real Ktor selector that counts the selects made through it. The lifetime assertions alone would
 * pass a constructor that ignored the injection and made a private selector, so the count is what
 * proves the client or socket under test actually used the one it was handed.
 */
private class RecordingSelectorManager(
    private val delegate: SelectorManager = SelectorManager(Dispatchers.IO),
) : SelectorManager by delegate {
    private val selectCalls = AtomicInteger()

    /** Completed the first time an `accept()` waits on this selector. */
    val acceptAwaited = CompletableDeferred<Unit>()

    /** Completed the first time a `read()` waits on this selector. */
    val readAwaited = CompletableDeferred<Unit>()

    val selects: Int get() = selectCalls.get()

    override suspend fun select(
        selectable: Selectable,
        interest: SelectInterest,
    ) {
        selectCalls.incrementAndGet()
        when (interest) {
            SelectInterest.ACCEPT -> {
                acceptAwaited.complete(Unit)
            }

            SelectInterest.READ -> {
                readAwaited.complete(Unit)
            }

            else -> {}
        }
        delegate.select(selectable, interest)
    }

    override fun close() = delegate.close()
}

/**
 * A one-connection loopback server outside Ktor, so the selector under test is only the client's.
 * The accepted socket is kept so [close] can shut both ends of the fixture and unblock a peer
 * sitting in a blocking Java read; cancelling the coroutine cannot interrupt one of those.
 */
private class LoopbackServer(
    private val respond: suspend (Socket) -> Unit,
) {
    private val server = ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val accepted = AtomicReference<Socket?>(null)
    private val job =
        scope.launch {
            val socket = runCatching { server.accept() }.getOrElse { return@launch }
            accepted.set(socket)
            socket.use { runCatching { respond(it) } }
        }

    val port: Int get() = server.localPort

    suspend fun close() {
        runCatching { server.close() }
        // Closing the accepted end is what unblocks a blocking read in `respond`; only then can the
        // worker be joined instead of leaking a live socket past the test.
        runCatching { accepted.get()?.close() }
        job.cancel()
        withTimeoutOrNull(5.seconds) { job.join() }
        scope.cancel()
    }
}

private fun loopbackServer(respond: suspend (Socket) -> Unit) = LoopbackServer(respond)
