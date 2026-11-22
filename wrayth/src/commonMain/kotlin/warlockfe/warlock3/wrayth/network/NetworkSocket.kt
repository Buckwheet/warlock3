package warlockfe.warlock3.wrayth.network

import co.touchlab.kermit.Logger
import io.ktor.network.selector.SelectorManager
import io.ktor.network.sockets.Socket
import io.ktor.network.sockets.aSocket
import io.ktor.network.sockets.isClosed
import io.ktor.network.sockets.openReadChannel
import io.ktor.network.sockets.openWriteChannel
import io.ktor.utils.io.ByteReadChannel
import io.ktor.utils.io.ByteWriteChannel
import io.ktor.utils.io.availableForRead
import io.ktor.utils.io.writeByteArray
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import warlockfe.warlock3.core.client.WarlockSocket
import warlockfe.warlock3.core.util.encodeWindows1252

class NetworkSocket(
    dispatcher: CoroutineDispatcher,
    selectorManager: SelectorManager? = null,
) : WarlockSocket {
    private val logger = Logger.withTag("NetworkSocket")

    // Only a selector this socket had to create is its to close; a shared one outlives it.
    private val ownsSelector = selectorManager == null
    private val selector = selectorManager ?: SelectorManager(dispatcher)
    private var socket: Socket? = null
    private var closed = false
    private lateinit var sendChannel: ByteWriteChannel
    private lateinit var receiveChannel: ByteReadChannel
    private val buffer = ByteArray(4096)

    override val isClosed: Boolean
        get() = closed || socket?.isClosed == true

    override suspend fun connect(
        host: String,
        port: Int,
    ) {
        logger.d { "Connecting to $host:$port" }
        try {
            val tcpSocket = aSocket(selector).tcp().connect(host, port)
            socket = tcpSocket
            sendChannel = tcpSocket.openWriteChannel(autoFlush = true)
            receiveChannel = tcpSocket.openReadChannel()
        } catch (e: Throwable) {
            close()
            throw e
        }
    }

    override suspend fun readLine(): String? {
        check(::receiveChannel.isInitialized) { "Socket not connected" }
        return receiveChannel.readWindows1252Line()
    }

    override suspend fun readAvailable(min: Int): String? {
        check(::receiveChannel.isInitialized) { "Socket not connected" }
        return receiveChannel.readWindows1252Available(buffer, min)
    }

    override fun ready(): Boolean {
        check(::receiveChannel.isInitialized) { "Socket not connected" }
        return receiveChannel.availableForRead > 0
    }

    override suspend fun write(text: String) {
        check(::sendChannel.isInitialized) { "Socket not connected" }
        sendChannel.writeByteArray(text.encodeWindows1252())
        sendChannel.flush()
    }

    override fun close() {
        logger.d { "Closing connection" }
        closed = true
        // SocketBase.close() returns at once: it arms the close flag and launches Ktor's finalizer
        // on the socket's own context. That finalizer cancels the writer parked on WRITE and closes
        // the TCP channel, but it cannot run if its context is cancelled here, and if both I/O jobs
        // had already finished their completion callbacks have run and will not close it either.
        // So only the application channels are cancelled, which lets the read pump's flushAndClose()
        // finish when nobody is draining it.
        val cause = CancellationException("Socket closed")
        socket?.close()
        if (::sendChannel.isInitialized) sendChannel.cancel(cause)
        if (::receiveChannel.isInitialized) receiveChannel.cancel(cause)
        if (ownsSelector) selector.close()
    }
}
