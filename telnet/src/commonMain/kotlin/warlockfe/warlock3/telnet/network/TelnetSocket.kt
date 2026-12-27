package warlockfe.warlock3.telnet.network

import co.touchlab.kermit.Logger
import io.ktor.network.selector.SelectorManager
import io.ktor.utils.io.availableForRead
import io.ktor.utils.io.readAvailable
import io.ktor.utils.io.writeFully
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.withTimeoutOrNull
import warlockfe.warlock3.core.network.SocketConnection
import warlockfe.warlock3.core.network.openPlainSocket
import warlockfe.warlock3.core.network.openTLSSocket
import kotlin.concurrent.atomics.AtomicBoolean
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.time.Duration

/**
 * The TCP (or TLS) connection to a telnet MUD, as bytes. Telnet's commands and the text encoding
 * are both byte-level affairs, so unlike the Wrayth socket nothing is decoded here; the client
 * runs the bytes through the telnet decoder and then the text decoder itself.
 */
@OptIn(ExperimentalAtomicApi::class)
open class TelnetSocket(
    ioDispatcher: CoroutineDispatcher,
    selectorManager: SelectorManager? = null,
) {
    private val logger = Logger.withTag("TelnetSocket")

    // Only a selector this socket had to create is its to close; a shared one outlives it.
    private val ownsSelector = selectorManager == null
    private val selector = selectorManager ?: SelectorManager(ioDispatcher)

    // Owns the IO the platform socket may run in the background (the iOS implementation drives
    // Network.framework from coroutines parented here), so closing the socket cancels it.
    private val scope = CoroutineScope(SupervisorJob() + ioDispatcher)
    private var connection: SocketConnection? = null
    private val closed = AtomicBoolean(false)

    val isClosed: Boolean
        get() = closed.load()

    suspend fun connect(
        host: String,
        port: Int,
        tls: Boolean,
    ) {
        logger.d { "Connecting to $host:$port (tls=$tls)" }
        try {
            connection =
                if (tls) {
                    openTLSSocket(
                        selectorManager = selector,
                        host = host,
                        port = port,
                        certificate = null,
                        coroutineContext = scope.coroutineContext,
                    )
                } else {
                    openPlainSocket(
                        selectorManager = selector,
                        host = host,
                        port = port,
                        coroutineContext = scope.coroutineContext,
                    )
                }
        } catch (e: Throwable) {
            close()
            throw e
        }
    }

    /**
     * Reads whatever has arrived into [buffer], waiting for at least one byte. The number of bytes
     * read, or -1 once the peer has gone and nothing is left: the end of a connection is where every
     * connection is headed, not an error.
     */
    suspend fun read(buffer: ByteArray): Int = channel().readChannel.readAvailable(buffer)

    /**
     * Waits up to [timeout] for more bytes. True when some are there (or the peer has gone, which
     * the next [read] reports); false when the wait ran out, meaning the server has stopped
     * sending for the moment.
     */
    suspend fun awaitContent(timeout: Duration): Boolean {
        val readChannel = channel().readChannel
        if (readChannel.availableForRead > 0 || readChannel.isClosedForRead) return true
        return withTimeoutOrNull(timeout) {
            readChannel.awaitContent()
            true
        } ?: (readChannel.availableForRead > 0 || readChannel.isClosedForRead)
    }

    open suspend fun write(bytes: ByteArray) {
        val writeChannel = channel().writeChannel
        writeChannel.writeFully(bytes)
        writeChannel.flush()
    }

    fun close() {
        // A concurrent close (EOF racing a window close) must not cancel channels another caller
        // already cancelled. The connection stays set so in-flight reads and writes see the
        // channel cancellation instead of channel()'s "Socket not connected".
        if (!closed.compareAndSet(false, true)) return
        logger.d { "Closing connection" }
        // Closing the connection alone waits for the writer to flush; a peer that stopped reading
        // parks it on WRITE forever. Cancel this connection's channels and scope so that wait ends,
        // while leaving the shared selector alive for other connections.
        val cause = CancellationException("Socket closed")
        val conn = connection
        conn?.close?.invoke()
        conn?.writeChannel?.cancel(cause)
        conn?.readChannel?.cancel(cause)
        scope.cancel(cause)
        if (ownsSelector) selector.close()
    }

    private fun channel(): SocketConnection = checkNotNull(connection) { "Socket not connected" }
}
