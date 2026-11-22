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
            val selector = client.selectorManager
            // Binding does not consult the selector, but accepting has to.
            val server = aSocket(selector).tcp().bind("127.0.0.1", 0)
            try {
                client.close()
                assertIs<ClosedSelectorException>(runCatching { withTimeout(timeout) { server.accept() } }.exceptionOrNull())
            } finally {
                runCatching { server.close() }
                runCatching { selector.close() }
            }
        }

    @Test
    fun consumersUseInjectedSelectorAndLeaveItOpen() =
        runBlocking {
            RecordingSelectorManager().use { shared ->
                aSocket(shared).tcp().bind("127.0.0.1", 0).use { server ->
                    val host = "127.0.0.1"
                    val port = (server.localAddress as InetSocketAddress).port
                    coroutineScope {
                        launch {
                            repeat(3) { n ->
                                server.accept().use { socket ->
                                    // Only the two consumers are answered, and only once their own
                                    // selector waits for READ; the third accept is the liveness probe.
                                    if (n > 1) return@use
                                    withTimeout(timeout) { shared.awaitRead() }
                                    socket.openWriteChannel(autoFlush = true).writeByteArray("hi\n".encodeToByteArray())
                                }
                            }
                        }
                        SgeClientImpl(Dispatchers.IO, shared).also { client ->
                            try {
                                assertTrue(withTimeout(timeout) { client.connect(SgeSettings(host, port, ByteArray(0), secure = false)) })
                            } finally {
                                client.close()
                            }
                        }
                        shared.rearm()
                        NetworkSocket(Dispatchers.IO, shared).also { socket ->
                            try {
                                withTimeout(timeout) { socket.connect(host, port) }
                                assertTrue(withTimeout(timeout) { socket.readLine() } == "hi")
                            } finally {
                                socket.close()
                            }
                        }
                        withTimeout(timeout) { aSocket(shared).tcp().connect(host, port) }.close()
                    }
                }
            }
        }
}

/** A real selector that reports the next READ wait, so a consumer must have registered interest. */
private class RecordingSelectorManager(
    private val delegate: SelectorManager = SelectorManager(Dispatchers.IO),
) : SelectorManager by delegate {
    private var read = CompletableDeferred<Unit>()

    fun rearm() {
        read = CompletableDeferred()
    }

    suspend fun awaitRead() = read.await()

    override suspend fun select(
        selectable: Selectable,
        interest: SelectInterest,
    ) {
        if (interest == SelectInterest.READ) read.complete(Unit)
        delegate.select(selectable, interest)
    }
}
