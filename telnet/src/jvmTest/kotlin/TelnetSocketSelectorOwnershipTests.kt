import io.ktor.network.selector.SelectInterest
import io.ktor.network.selector.Selectable
import io.ktor.network.selector.SelectorManager
import io.ktor.network.sockets.InetSocketAddress
import io.ktor.network.sockets.aSocket
import io.ktor.network.sockets.openWriteChannel
import io.ktor.utils.io.writeByteArray
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import warlockfe.warlock3.telnet.network.TelnetSocket
import kotlin.test.Test
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

private val timeout = 5.seconds

/** Closing one telnet connection must not take the shared selector down with it. */
class TelnetSocketSelectorOwnershipTests {
    @Test
    fun socketUsesInjectedSelectorAndLeavesItOpen() =
        runBlocking {
            RecordingSelectorManager().use { shared ->
                // Bound on the selector under test: the socket's READ completes the reply, and the
                // accept after close shows the selector is still running.
                aSocket(shared).tcp().bind("127.0.0.1", 0).use { server ->
                    val host = "127.0.0.1"
                    val port = (server.localAddress as InetSocketAddress).port
                    coroutineScope {
                        launch {
                            repeat(2) { n ->
                                server.accept().use { socket ->
                                    if (n > 0) return@use
                                    withTimeout(timeout) { shared.awaitRead() }
                                    // One byte, because a read may return less than was sent.
                                    socket.openWriteChannel(autoFlush = true).writeByteArray(byteArrayOf('a'.code.toByte()))
                                }
                            }
                        }
                        val socket = TelnetSocket(Dispatchers.IO, shared)
                        try {
                            withTimeout(timeout) { socket.connect(host, port, tls = false) }
                            val buffer = ByteArray(1)
                            assertTrue(withTimeout(timeout) { socket.read(buffer) } == 1)
                            assertTrue(buffer.decodeToString() == "a")
                        } finally {
                            socket.close()
                        }
                        withTimeout(timeout) { aSocket(shared).tcp().connect(host, port) }.close()
                    }
                }
            }
        }
}

/** A real selector that reports the next READ wait, so the socket must have registered interest. */
private class RecordingSelectorManager(
    private val delegate: SelectorManager = SelectorManager(Dispatchers.IO),
) : SelectorManager by delegate {
    private val read = CompletableDeferred<Unit>()

    suspend fun awaitRead() = read.await()

    override suspend fun select(
        selectable: Selectable,
        interest: SelectInterest,
    ) {
        if (interest == SelectInterest.READ) read.complete(Unit)
        delegate.select(selectable, interest)
    }
}
