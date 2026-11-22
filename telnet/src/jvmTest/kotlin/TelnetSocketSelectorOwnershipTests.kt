import io.ktor.network.selector.SelectorManager
import io.ktor.network.sockets.InetSocketAddress
import io.ktor.network.sockets.aSocket
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import warlockfe.warlock3.telnet.network.TelnetSocket
import kotlin.test.Test
import kotlin.time.Duration.Companion.seconds

/**
 * The telnet socket is handed the container's shared selector, so closing one connection must not
 * take the selector (and every other connection using it) down with it.
 */
class TelnetSocketSelectorOwnershipTests {
    @Test
    fun injectedSelectorManagerOutlivesTheSocket() =
        runBlocking {
            val shared = SelectorManager(Dispatchers.IO)
            try {
                TelnetSocket(Dispatchers.IO, shared).close()
                // Still usable: opening a socket goes through the selector, and a closed one throws.
                val server = aSocket(shared).tcp().bind("127.0.0.1", 0)
                try {
                    val port = (server.localAddress as InetSocketAddress).port
                    withTimeout(5.seconds) { aSocket(shared).tcp().connect("127.0.0.1", port) }.close()
                } finally {
                    server.close()
                }
            } finally {
                shared.close()
            }
        }
}
