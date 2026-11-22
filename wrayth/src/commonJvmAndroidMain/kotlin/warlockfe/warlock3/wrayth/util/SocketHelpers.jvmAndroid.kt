package warlockfe.warlock3.wrayth.util

import io.ktor.network.selector.SelectorManager
import io.ktor.network.sockets.Socket
import io.ktor.network.sockets.aSocket
import io.ktor.network.sockets.openReadChannel
import io.ktor.network.sockets.openWriteChannel
import io.ktor.network.tls.tls
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import java.security.KeyStore
import java.security.cert.CertificateFactory
import java.util.concurrent.atomic.AtomicBoolean
import javax.net.ssl.TrustManagerFactory
import javax.net.ssl.X509TrustManager
import kotlin.coroutines.CoroutineContext

actual suspend fun openPlainSocket(
    selectorManager: SelectorManager,
    host: String,
    port: Int,
    coroutineContext: CoroutineContext,
): TLSSocketConnection {
    val socket =
        aSocket(selectorManager)
            .tcp()
            .connect(host, port)
    val closed = AtomicBoolean(false)
    return TLSSocketConnection(
        readChannel = socket.openReadChannel(),
        writeChannel = socket.openWriteChannel(autoFlush = true),
        close = {
            // SocketBase.close() arms the close flag and launches Ktor's finalizer on the socket's
            // context. The finalizer waits for the I/O pumps, so a writer parked on WRITE would
            // keep it waiting forever. Capture the pumps first, arm the flag, then cancel only
            // those: the finalizer is not among them and still closes the channel. Cancelling the
            // socket context would kill it, so a second close must not capture it either.
            if (closed.compareAndSet(false, true)) {
                val cause = CancellationException("Socket closed")
                val priorJobs = socket.pumpJobs()
                socket.close()
                priorJobs.forEach { it.cancel(cause) }
            }
        },
    )
}

actual suspend fun openTLSSocket(
    selectorManager: SelectorManager,
    host: String,
    port: Int,
    certificate: ByteArray?,
    coroutineContext: CoroutineContext,
): TLSSocketConnection {
    val rawSocket =
        aSocket(selectorManager)
            .tcp()
            .connect(host, port)
    val socket =
        rawSocket.tls(coroutineContext = coroutineContext) {
            if (certificate == null) {
                // The default trust manager (the platform's CA store) does the checking; the
                // server name is what it checks the certificate against, and what goes out as
                // SNI.
                serverName = host
            } else {
                val keyStore = KeyStore.getInstance(KeyStore.getDefaultType())
                keyStore.load(null)
                val certFactory = CertificateFactory.getInstance("X.509")
                val cert = certFactory.generateCertificate(certificate.inputStream())
                keyStore.setCertificateEntry("ca", cert)
                val tmf = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm())
                tmf.init(keyStore)
                trustManager = tmf.trustManagers.first { it is X509TrustManager } as X509TrustManager
            }
        }
    val closed = AtomicBoolean(false)
    return TLSSocketConnection(
        readChannel = socket.openReadChannel(),
        writeChannel = socket.openWriteChannel(autoFlush = true),
        close = {
            // The TLS wrapper closes the raw socket when its handshake job completes; close the
            // raw socket too, and cancel the I/O pumps it had before either close, so a writer
            // parked on WRITE wakes. The raw socket's own close finalizer is not among them, so
            // it still runs; cancelling the raw socket's context would kill it.
            if (closed.compareAndSet(false, true)) {
                val cause = CancellationException("Socket closed")
                val priorJobs = rawSocket.pumpJobs()
                socket.close()
                rawSocket.close()
                priorJobs.forEach { it.cancel(cause) }
            }
        },
    )
}

/** The I/O jobs already running in this socket's own context, excluding any later finalizer. */
private fun Socket.pumpJobs(): List<Job> = coroutineContext[Job]?.children?.toList().orEmpty()
