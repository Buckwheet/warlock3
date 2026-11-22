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

private val timeout = 5.seconds
private val reply = "hello".encodeToByteArray()

/** Closing one telnet connection must not take the shared selector down with it. */
class TelnetSocketSelectorOwnershipTests {
    @Test
    fun injectedSelectorIsUsedByAndOutlivesTheSocket() =
        runBlocking {
            val shared = RecordingSelectorManager()
            val serverSelector = SelectorManager(Dispatchers.IO)
            val server = aSocket(serverSelector).tcp().bind("127.0.0.1", 0)
            try {
                val host = "127.0.0.1"
                val port = (server.localAddress as InetSocketAddress).port
                // Answer only once the socket's selector waits for READ: a buffered reply could
                // make a private selector look used.
                val accepted =
                    async {
                        server.accept().use { socket ->
                            withTimeout(timeout) { shared.readAwaited.await() }
                            socket.openWriteChannel(autoFlush = true).writeByteArray(reply)
                        }
                    }
                val socket = TelnetSocket(Dispatchers.IO, shared)
                try {
                    withTimeout(timeout) { socket.connect(host, port, tls = false) }
                    val buffer = ByteArray(reply.size)
                    assertEquals(reply.size, withTimeout(timeout) { socket.read(buffer) })
                    assertEquals(reply.decodeToString(), buffer.decodeToString())
                } finally {
                    socket.close()
                }
                accepted.await()
                // A second server on the shared selector: only a live selector, not the connect
                // backlog, can complete its accept once interest has been observed.
                val live = aSocket(shared).tcp().bind(host, 0)
                try {
                    val livePort = (live.localAddress as InetSocketAddress).port
                    val next = async { withTimeout(timeout) { live.accept() } }
                    withTimeout(timeout) { shared.acceptAwaited.await() }
                    withTimeout(timeout) { aSocket(shared).tcp().connect(host, livePort) }.close()
                    next.await().close()
                } finally {
                    live.close()
                }
            } finally {
                server.close()
                serverSelector.close()
                shared.close()
            }
        }
}

/** A real selector that reports the first read and accept waits, proving the shared one was used. */
private class RecordingSelectorManager(
    private val delegate: SelectorManager = SelectorManager(Dispatchers.IO),
) : SelectorManager by delegate {
    val readAwaited = CompletableDeferred<Unit>()
    val acceptAwaited = CompletableDeferred<Unit>()

    override suspend fun select(
        selectable: Selectable,
        interest: SelectInterest,
    ) {
        if (interest == SelectInterest.READ) readAwaited.complete(Unit)
        if (interest == SelectInterest.ACCEPT) acceptAwaited.complete(Unit)
        delegate.select(selectable, interest)
    }
}
