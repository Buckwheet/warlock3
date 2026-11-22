import io.ktor.network.selector.SelectorManager
import io.ktor.network.sockets.InetSocketAddress
import io.ktor.network.sockets.aSocket
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import warlockfe.warlock3.wrayth.network.NetworkSocket
import warlockfe.warlock3.wrayth.network.SgeClientImpl
import java.nio.channels.ClosedSelectorException
import kotlin.test.Test
import kotlin.test.assertIs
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
        val client = SgeClientImpl(Dispatchers.IO)
        val selector = client.selectorManager
        client.close()

        val error =
            runCatching {
                runBlocking {
                    withTimeout(5.seconds) {
                        aSocket(selector).tcp().connect("127.0.0.1", 1)
                    }
                }
            }.exceptionOrNull()
        assertIs<ClosedSelectorException>(error)
    }

    @Test
    fun injectedSgeSelectorManagerOutlivesTheClient() =
        runBlocking {
            val shared = SelectorManager(Dispatchers.IO)
            try {
                val client = SgeClientImpl(Dispatchers.IO, shared)
                client.close()
                assertUsable(shared)
            } finally {
                shared.close()
            }
        }

    @Test
    fun injectedSelectorManagerOutlivesTheNetworkSocket() =
        runBlocking {
            val shared = SelectorManager(Dispatchers.IO)
            try {
                NetworkSocket(Dispatchers.IO, shared).close()
                assertUsable(shared)
            } finally {
                shared.close()
            }
        }

    private suspend fun assertUsable(selector: SelectorManager) {
        val server = aSocket(selector).tcp().bind("127.0.0.1", 0)
        try {
            val port = (server.localAddress as InetSocketAddress).port
            val socket = withTimeout(5.seconds) { aSocket(selector).tcp().connect("127.0.0.1", port) }
            socket.close()
        } finally {
            server.close()
        }
    }
}
