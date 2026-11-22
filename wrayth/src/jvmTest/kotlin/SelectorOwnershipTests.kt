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
import warlockfe.warlock3.core.sge.SgeSettings
import warlockfe.warlock3.wrayth.network.NetworkSocket
import warlockfe.warlock3.wrayth.network.SgeClientImpl
import java.io.DataInputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.nio.channels.ClosedSelectorException
import java.util.concurrent.atomic.AtomicInteger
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
                    // The SGE handshake: "K\n" in, a 32-byte password hash out. The connection is then
                    // closed so the client's read loop finishes instead of waiting on a silent peer.
                    DataInputStream(socket.getInputStream()).readFully(ByteArray(2))
                    socket.getOutputStream().write(ByteArray(32))
                    socket.getOutputStream().flush()
                }
            try {
                val client = SgeClientImpl(Dispatchers.IO, shared)
                // Not a private copy quietly replacing the one it was handed.
                assertSame(shared, client.selectorManager)
                assertTrue(
                    client.connect(SgeSettings("127.0.0.1", server.port, ByteArray(0), secure = false)),
                )
                client.close()

                assertTrue(shared.selects > 0, "the SGE client never used the injected selector")
                assertUsable(shared)
            } finally {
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
                    val reader = socket.getInputStream().bufferedReader(Charsets.ISO_8859_1)
                    val line = reader.readLine()
                    socket.getOutputStream().write("$line\r\n".toByteArray(Charsets.ISO_8859_1))
                    socket.getOutputStream().flush()
                }
            try {
                val socket = NetworkSocket(Dispatchers.IO, shared)
                socket.connect("127.0.0.1", server.port)
                socket.write("pong\r\n")
                assertEquals("pong", socket.readLine())
                socket.close()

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
                aSocket(selector).tcp().connect("127.0.0.1", port).close()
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

    val selects: Int get() = selectCalls.get()

    override suspend fun select(
        selectable: Selectable,
        interest: SelectInterest,
    ) {
        selectCalls.incrementAndGet()
        if (interest == SelectInterest.ACCEPT) acceptAwaited.complete(Unit)
        delegate.select(selectable, interest)
    }

    override fun close() = delegate.close()
}

/**
 * A one-connection loopback server outside Ktor, so the selector under test is only the client's.
 * It closes the accepted socket once [respond] returns, which also ends the client's connection.
 */
private class LoopbackServer(
    respond: (Socket) -> Unit,
) {
    private val server = ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val job =
        scope.launch {
            server.accept().use(respond)
        }

    val port: Int get() = server.localPort

    fun close() {
        runCatching { server.close() }
        job.cancel()
        scope.cancel()
    }
}

private fun loopbackServer(respond: (Socket) -> Unit) = LoopbackServer(respond)
