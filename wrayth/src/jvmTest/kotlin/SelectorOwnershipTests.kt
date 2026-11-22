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
import warlockfe.warlock3.core.sge.SgeSettings
import warlockfe.warlock3.wrayth.network.SgeClientImpl
import java.nio.channels.ClosedSelectorException
import kotlin.test.Test
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

/**
 * A selector owns a thread and native descriptors, so who closes it matters: a client that made its
 * own must not leak it, and one handed a shared selector must leave it running.
 */
class SelectorOwnershipTests {
    @Test
    fun ownedSelectorIsClosedByClose(): Unit =
        runBlocking {
            val client = SgeClientImpl(Dispatchers.IO)
            val selector = client.selectorManager
            // Binding does not consult the selector, but accepting has to; that makes a closed selector
            // the expected failure rather than the OS refusing the connection first.
            val server = aSocket(selector).tcp().bind("127.0.0.1", 0)
            try {
                client.close()
                assertIs<ClosedSelectorException>(
                    runCatching { withTimeout(5.seconds) { server.accept() } }.exceptionOrNull(),
                )
            } finally {
                // If close() leaked the owned selector, the test must still release it and its thread.
                runCatching { client.close() }
                runCatching { selector.close() }
                runCatching { server.close() }
            }
        }

    @Test
    fun injectedSelectorIsUsedByAndOutlivesTheClient() =
        runBlocking {
            val shared = RecordingSelectorManager()
            val serverSelector = SelectorManager(Dispatchers.IO)
            val server = aSocket(serverSelector).tcp().bind("127.0.0.1", 0)
            val port = (server.localAddress as InetSocketAddress).port
            try {
                val accepted =
                    async {
                        server.accept().use { socket ->
                            // Answer only once the client's selector waits for READ: a loopback connect
                            // with an already-buffered reply can complete without a single select().
                            withTimeout(5.seconds) { shared.readAwaited.await() }
                            socket.openWriteChannel(autoFlush = true).writeByteArray(ByteArray(32))
                        }
                    }
                val client = SgeClientImpl(Dispatchers.IO, shared)
                try {
                    assertTrue(
                        withTimeout(5.seconds) {
                            client.connect(SgeSettings("127.0.0.1", port, ByteArray(0), secure = false))
                        },
                    )
                } finally {
                    client.close()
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
