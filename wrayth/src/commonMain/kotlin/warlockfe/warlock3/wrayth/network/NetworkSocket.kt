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
import kotlinx.coroutines.Job
import warlockfe.warlock3.core.client.WarlockSocket
import warlockfe.warlock3.core.util.encodeWindows1252
import kotlin.concurrent.atomics.AtomicBoolean
import kotlin.concurrent.atomics.ExperimentalAtomicApi

@OptIn(ExperimentalAtomicApi::class)
class NetworkSocket(
    dispatcher: CoroutineDispatcher,
    selectorManager: SelectorManager? = null,
) : WarlockSocket {
    private val logger = Logger.withTag("NetworkSocket")

    // Only a selector this socket had to create is its to close; a shared one outlives it.
    private val ownsSelector = selectorManager == null
    private val selector = selectorManager ?: SelectorManager(dispatcher)
    private var socket: Socket? = null
    private val closed = AtomicBoolean(false)
    private lateinit var sendChannel: ByteWriteChannel
    private lateinit var receiveChannel: ByteReadChannel
    private val buffer = ByteArray(4096)

    override val isClosed: Boolean
        get() = closed.load() || socket?.isClosed == true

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
        // A remote disconnect and a window close can race; only the first may arm the flag and
        // capture the pumps, or the second would cancel the finalizer the first launched.
        if (!closed.compareAndSet(false, true)) return
        logger.d { "Closing connection" }
        // SocketBase.close() returns at once: it arms the close flag and launches Ktor's finalizer
        // on the socket's own context. The finalizer waits for the I/O pumps before closing the TCP
        // channel, so a writer parked on WRITE would keep it waiting forever. Capture the pumps that
        // exist before the finalizer is launched, arm the flag, then cancel only those: the parked
        // writer wakes, the finalizer (never in priorJobs) still runs, and cancelling the socket
        // context itself would kill it.
        val cause = CancellationException("Socket closed")
        val priorJobs =
            socket
                ?.coroutineContext
                ?.get(Job)
                ?.children
                ?.toList()
                .orEmpty()
        socket?.close()
        priorJobs.forEach { it.cancel(cause) }
        if (::sendChannel.isInitialized) sendChannel.cancel(cause)
        if (::receiveChannel.isInitialized) receiveChannel.cancel(cause)
        if (ownsSelector) selector.close()
    }
}
