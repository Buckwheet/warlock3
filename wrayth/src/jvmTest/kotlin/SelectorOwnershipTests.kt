import io.ktor.network.selector.SelectInterest
import io.ktor.network.selector.Selectable
import io.ktor.network.selector.SelectorManager
import io.ktor.network.sockets.InetSocketAddress
import io.ktor.network.sockets.aSocket
import io.ktor.network.sockets.openWriteChannel
import io.ktor.utils.io.writeByteArray
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import warlockfe.warlock3.core.sge.SgeSettings
import warlockfe.warlock3.wrayth.network.NetworkSocket
import warlockfe.warlock3.wrayth.network.SgeClientImpl
import java.nio.channels.ClosedSelectorException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

private val timeout = 5.seconds
private val reply = "hi\n".encodeToByteArray()

/** Who closes a selector matters: an owned one must not leak, and a shared one must survive. */
class SelectorOwnershipTests {
    @Test
    fun ownedSelectorIsClosedByClose(): Unit =
        runBlocking {
            val client = SgeClientImpl(Dispatchers.IO)
            val selector = client.selectorManager
            // Binding does not consult the selector, but accepting has to.
            val server = aSocket(selector).tcp().bind("127.0.0.1", 0)
            try {
                client.close()
                assertIs<ClosedSelectorException>(runCatching { withTimeout(timeout) { server.accept() } }.exceptionOrNull())
            } finally {
                runCatching { client.close() }
                runCatching { selector.close() }
                runCatching { server.close() }
            }
        }

    @Test
    fun sgeClientUsesInjectedSelectorAndLeavesItOpen() =
        runBlocking {
            val shared = RecordingSelectorManager()
            try {
                loopback(shared) { host, port ->
                    val client = SgeClientImpl(Dispatchers.IO, shared)
                    try {
                        assertTrue(withTimeout(timeout) { client.connect(SgeSettings(host, port, ByteArray(0), secure = false)) })
                    } finally {
                        client.close()
                    }
                }
            } finally {
                shared.close()
            }
        }

    @Test
    fun networkSocketUsesInjectedSelectorAndLeavesItOpen() =
        runBlocking {
            val shared = RecordingSelectorManager()
            try {
                loopback(shared) { host, port ->
                    val socket = NetworkSocket(Dispatchers.IO, shared)
                    try {
                        withTimeout(timeout) { socket.connect(host, port) }
                        assertEquals("hi", withTimeout(timeout) { socket.readLine() })
                    } finally {
                        socket.close()
                    }
                }
            } finally {
                shared.close()
            }
        }

    /**
     * Answers only after the client's selector waits for READ, so a buffered reply cannot make a
     * private selector look used; then repeats that as an accept, which only a live selector does.
     */
    private suspend fun CoroutineScope.loopback(
        shared: RecordingSelectorManager,
        exchange: suspend (host: String, port: Int) -> Unit,
    ) {
        val serverSelector = SelectorManager(Dispatchers.IO)
        val server = aSocket(serverSelector).tcp().bind("127.0.0.1", 0)
        try {
            val host = "127.0.0.1"
            val port = (server.localAddress as InetSocketAddress).port
            val accepted =
                async {
                    server.accept().use { socket ->
                        withTimeout(timeout) { shared.readAwaited.await() }
                        socket.openWriteChannel(autoFlush = true).writeByteArray(reply)
                    }
                }
            exchange(host, port)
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
