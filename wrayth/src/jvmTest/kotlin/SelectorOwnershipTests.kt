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
import warlockfe.warlock3.core.sge.SgeSettings
import warlockfe.warlock3.wrayth.network.NetworkSocket
import warlockfe.warlock3.wrayth.network.SgeClientImpl
import java.nio.channels.ClosedSelectorException
import kotlin.test.Test
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

private val timeout = 5.seconds

/** Who closes a selector matters: an owned one must not leak, and a shared one must survive. */
class SelectorOwnershipTests {
    @Test
    fun ownedSelectorIsClosedByClose(): Unit =
        runBlocking {
            val client = SgeClientImpl(Dispatchers.IO)
            try {
                // Binding ignores the selector; accepting consults it.
                aSocket(client.selectorManager).tcp().bind("127.0.0.1", 0).use { server ->
                    client.close()
                    val accept = runCatching { withTimeout(timeout) { server.accept() } }
                    accept.getOrNull()?.close()
                    assertIs<ClosedSelectorException>(accept.exceptionOrNull())
                }
            } finally {
                // The regression under test is that client.close() closed this selector; close it
                // here too so a bind failure or failed assertion cannot leak the selector thread.
                client.close()
                client.selectorManager.close()
            }
        }

    @Test
    fun consumersUseSharedSelectorAndLeaveItOpen(): Unit =
        runBlocking {
            SelectorManager(Dispatchers.IO).use { shared ->
                aSocket(shared).tcp().bind("127.0.0.1", 0).use { server ->
                    val host = "127.0.0.1"
                    val port = (server.localAddress as InetSocketAddress).port
                    val sge = RecordingSelectorManager(shared)
                    launch { replyAfterRead(sge, { server.accept() }, "hi\n".encodeToByteArray()) }
                    SgeClientImpl(Dispatchers.IO, sge).also { client ->
                        try {
                            assertTrue(withTimeout(timeout) { client.connect(SgeSettings(host, port, ByteArray(0), secure = false)) })
                        } finally {
                            client.close()
                        }
                    }
                    probeAccept(shared, host) { aSocket(shared).tcp().connect(host, it).close() }
                    val net = RecordingSelectorManager(shared)
                    launch { replyAfterRead(net, { server.accept() }, "hi\n".encodeToByteArray()) }
                    NetworkSocket(Dispatchers.IO, net).also { client ->
                        try {
                            withTimeout(timeout) { client.connect(host, port) }
                            assertTrue(withTimeout(timeout) { client.readLine() } == "hi")
                        } finally {
                            client.close()
                        }
                    }
                    probeAccept(shared, host) { aSocket(shared).tcp().connect(host, it).close() }
                }
            }
        }
}

/** Answers only once [recorder] waits for READ, so the consumer's interest reached the shared selector. */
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
