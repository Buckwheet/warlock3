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
    return TLSSocketConnection(
        readChannel = socket.openReadChannel(),
        writeChannel = socket.openWriteChannel(autoFlush = true),
        close = tcpCloseCallback(socket),
    )
}

actual suspend fun openTLSSocket(
    selectorManager: SelectorManager,
    host: String,
    port: Int,
    certificate: ByteArray?,
    coroutineContext: CoroutineContext,
): TLSSocketConnection {
    // Keep the raw socket so the close callback can tear both down; the TLS wrapper does not
    // expose it.
    lateinit var rawSocket: Socket
    val socket =
        aSocket(selectorManager)
            .tcp()
            .connect(host, port)
            .also { rawSocket = it }
            .tls(coroutineContext = coroutineContext) {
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
    return TLSSocketConnection(
        readChannel = socket.openReadChannel(),
        writeChannel = socket.openWriteChannel(autoFlush = true),
        close = tcpCloseCallback(rawSocket, socket),
    )
}

/**
 * Closing a socket arms its close flag and launches Ktor's finalizer on the socket's context. The
 * finalizer waits for the I/O pumps, so a writer parked on WRITE would keep it waiting forever.
 * Capture the pumps first, then close the sockets and cancel only those pumps: the finalizer is not
 * among them and still closes the channel, and cancelling the socket context would kill it.
 */
private fun tcpCloseCallback(
    rawSocket: Socket,
    outerSocket: Socket? = null,
): () -> Unit {
    val closed = AtomicBoolean(false)
    return {
        if (closed.compareAndSet(false, true)) {
            val cause = CancellationException("Socket closed")
            val priorJobs =
                rawSocket.coroutineContext[Job]
                    ?.children
                    ?.toList()
                    .orEmpty()
            outerSocket?.close()
            rawSocket.close()
            priorJobs.forEach { it.cancel(cause) }
        }
    }
}
