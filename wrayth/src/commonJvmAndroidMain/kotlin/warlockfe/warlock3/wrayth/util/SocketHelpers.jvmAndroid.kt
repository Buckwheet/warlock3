package warlockfe.warlock3.wrayth.util

import io.ktor.network.selector.SelectorManager
import io.ktor.network.sockets.aSocket
import io.ktor.network.sockets.openReadChannel
import io.ktor.network.sockets.openWriteChannel
import io.ktor.network.tls.tls
import java.security.KeyStore
import java.security.cert.CertificateFactory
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
        close = {
            // Arming the close flag makes Ktor's finalizer cancel a writer parked on WRITE and
            // close the TCP channel once the I/O jobs finish. Cancelling the socket context here
            // would kill that finalizer, and its completion callbacks may already have run.
            socket.close()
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
    return TLSSocketConnection(
        readChannel = socket.openReadChannel(),
        writeChannel = socket.openWriteChannel(autoFlush = true),
        close = {
            // The TLS wrapper closes the raw socket when its handshake job completes; close the
            // raw socket too so its finalizer cancels a writer parked on WRITE and closes the
            // channel. Cancelling the raw socket's context would kill that finalizer.
            socket.close()
            rawSocket.close()
        },
    )
}
