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
import warlockfe.warlock3.telnet.network.TelnetSocket
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

/**
 * The telnet socket is handed the container's shared selector, so closing one connection must not
 * take the selector (and every other connection using it) down with it.
 *
 * The connection runs over loopback through a selector that counts its selects: the lifetime
 * assertion alone would pass a constructor that ignored the injection and made a private selector.
 */
class TelnetSocketSelectorOwnershipTests {
    @Test
    fun injectedSelectorManagerIsUsedByAndOutlivesTheSocket() =
        runBlocking {
            val shared = RecordingSelectorManager()
            val server =
                loopbackServer { socket ->
                    socket.soTimeout = 5_000
                    val buffer = ByteArray(5)
                    var read = 0
                    while (read < buffer.size) {
                        val count = socket.getInputStream().read(buffer, read, buffer.size - read)
                        if (count < 0) break
                        read += count
                    }
                    // Echo only after the socket's selector has waited for READ: a loopback connect
                    // plus an already-buffered reply can complete without a single select(), which
                    // would make the "used the injected selector" assertion flaky.
                    withTimeout(5.seconds) { shared.readAwaited.await() }
                    socket.getOutputStream().write(buffer, 0, read)
                    socket.getOutputStream().flush()
                }
            try {
                val socket = TelnetSocket(Dispatchers.IO, shared)
                try {
                    withTimeout(5.seconds) { socket.connect("127.0.0.1", server.port, tls = false) }
                    withTimeout(5.seconds) { socket.write("hello".toByteArray()) }

                    val echoed = StringBuilder()
                    while (echoed.length < 5) {
                        val buffer = ByteArray(16)
                        val count = withTimeout(5.seconds) { socket.read(buffer) }
                        if (count <= 0) break
                        echoed.append(String(buffer, 0, count))
                    }
                    assertEquals("hello", echoed.toString())
                } finally {
                    socket.close()
                }

                assertTrue(shared.selects > 0, "the socket never used the injected selector")
                assertUsable(shared)
            } finally {
                // The peer's blocking reads are interrupted by closing its end, and the worker is
                // joined; cancelling the coroutine alone would leave it on a live Java socket.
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
 * A real Ktor selector that counts the selects made through it, so a test can prove the injected
 * instance was used rather than a private one created in its place.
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
