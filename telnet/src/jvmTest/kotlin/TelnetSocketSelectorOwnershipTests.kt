import io.ktor.network.selector.SelectInterest
import io.ktor.network.selector.Selectable
import io.ktor.network.selector.SelectorManager
import io.ktor.network.sockets.InetSocketAddress
import io.ktor.network.sockets.Socket
import io.ktor.network.sockets.aSocket
import io.ktor.network.sockets.openWriteChannel
import io.ktor.utils.io.writeByteArray
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.receiveAsFlow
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
    fun socketUsesSharedSelectorAndLeavesItOpen(): Unit =
        runBlocking {
            SelectorManager(Dispatchers.IO).use { shared ->
                aSocket(shared).tcp().bind("127.0.0.1", 0).use { server ->
                    val host = "127.0.0.1"
                    val port = (server.localAddress as InetSocketAddress).port
                    val recorder = RecordingSelectorManager(shared)
                    launch { replyAfterRead(recorder, { server.accept() }, byteArrayOf('a'.code.toByte())) }
                    val socket = TelnetSocket(Dispatchers.IO, recorder)
                    try {
                        withTimeout(timeout) { socket.connect(host, port, tls = false) }
                        // One byte, because a read may return less than was sent.
                        val buffer = ByteArray(1)
                        assertTrue(withTimeout(timeout) { socket.read(buffer) } == 1)
                        assertTrue(buffer.decodeToString() == "a")
                    } finally {
                        socket.close()
                    }
                    probeAccept(shared, host) { aSocket(shared).tcp().connect(host, it).close() }
                }
            }
        }
}

/** Answers only once [recorder] waits for READ, so the socket's interest reached the shared selector. */
private suspend fun replyAfterRead(
    recorder: RecordingSelectorManager,
    accept: suspend () -> Socket,
    reply: ByteArray,
) {
    accept().use {
        recorder.await(SelectInterest.READ)
        it.openWriteChannel(autoFlush = true).writeByteArray(reply)
    }
}

/** Connects only once a fresh accept parks on [shared], so a dead selector cannot pass unnoticed. */
private suspend fun probeAccept(
    shared: SelectorManager,
    host: String,
    connect: suspend (Int) -> Unit,
) {
    val probe = RecordingSelectorManager(shared)
    // One deadline owns the readiness wait and the accept, so a selector that stops servicing
    // readiness fails the test rather than leaving a suspended accept to hang the suite.
    withTimeout(timeout) {
        coroutineScope {
            aSocket(probe).tcp().bind(host, 0).use { server ->
                val accepted = async { server.accept() }
                probe.await(SelectInterest.ACCEPT)
                connect((server.localAddress as InetSocketAddress).port)
                accepted.await().close()
            }
        }
    }
}

/** A real selector that reports the interests asked of it; one instance per consumer or probe. */
private class RecordingSelectorManager(
    private val delegate: SelectorManager,
) : SelectorManager by delegate {
    private val events = Channel<SelectInterest>(Channel.UNLIMITED)

    suspend fun await(interest: SelectInterest) = withTimeout(timeout) { events.receiveAsFlow().first { it == interest } }

    override suspend fun select(
        selectable: Selectable,
        interest: SelectInterest,
    ) {
        events.trySend(interest)
        delegate.select(selectable, interest)
    }
}
