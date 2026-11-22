import io.ktor.network.selector.SelectInterest
import io.ktor.network.selector.Selectable
import io.ktor.network.selector.SelectorManager
import io.ktor.network.sockets.InetSocketAddress
import io.ktor.network.sockets.aSocket
import io.ktor.network.sockets.openWriteChannel
import io.ktor.utils.io.writeByteArray
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import warlockfe.warlock3.telnet.network.TelnetSocket
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.time.Duration.Companion.seconds

/**
 * The telnet socket is handed the container's shared selector, so closing one connection must not
 * take the selector (and every other connection using it) down with it.
 */
class TelnetSocketSelectorOwnershipTests {
    @Test
    fun injectedSelectorIsUsedByAndOutlivesTheSocket() =
        runBlocking {
            val shared = RecordingSelectorManager()
            val serverSelector = SelectorManager(Dispatchers.IO)
            val server = aSocket(serverSelector).tcp().bind("127.0.0.1", 0)
            val port = (server.localAddress as InetSocketAddress).port
            try {
                val accepted =
                    async {
                        server.accept().use { socket ->
                            // Echo only after the socket's selector waits for READ: a loopback connect with
                            // an already-buffered reply can complete without a single select().
                            withTimeout(5.seconds) { shared.readAwaited.await() }
                            socket.openWriteChannel(autoFlush = true).writeByteArray("hello".toByteArray())
                        }
                    }
                val socket = TelnetSocket(Dispatchers.IO, shared)
                try {
                    withTimeout(5.seconds) { socket.connect("127.0.0.1", port, tls = false) }
                    withTimeout(5.seconds) { socket.write("hello".toByteArray()) }
                    val echoed = ByteArray(16)
                    val count = withTimeout(5.seconds) { socket.read(echoed) }
                    assertEquals("hello", String(echoed, 0, count))
                } finally {
                    socket.close()
                }
                accepted.await()
                assertUsable(shared)
            } finally {
                server.close()
                serverSelector.close()
                shared.close()
            }
        }

    /** Accepting and connecting are what have to go through a live selector. */
    private suspend fun assertUsable(selector: RecordingSelectorManager) {
        val server = aSocket(selector).tcp().bind("127.0.0.1", 0)
        try {
            val port = (server.localAddress as InetSocketAddress).port
            withTimeout(5.seconds) { aSocket(selector).tcp().connect("127.0.0.1", port) }.close()
            withTimeout(5.seconds) { server.accept() }.close()
        } finally {
            server.close()
        }
    }
}

/**
 * A real Ktor selector that reports the first time a read waits on it, so a test can prove the
 * injected instance was used rather than a private one created in its place.
 */
private class RecordingSelectorManager(
    private val delegate: SelectorManager = SelectorManager(Dispatchers.IO),
) : SelectorManager by delegate {
    val readAwaited = CompletableDeferred<Unit>()

    override suspend fun select(
        selectable: Selectable,
        interest: SelectInterest,
    ) {
        if (interest == SelectInterest.READ) readAwaited.complete(Unit)
        delegate.select(selectable, interest)
    }
}
