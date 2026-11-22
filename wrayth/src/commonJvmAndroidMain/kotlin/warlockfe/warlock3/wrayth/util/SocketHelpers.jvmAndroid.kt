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
            // close() waits for any buffered output; cancelling the context aborts a writer that
            // is parked on WRITE because the peer stopped reading.
            socket.close()
            socket.socketContext.cancel()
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
            // The TLS wrapper's close() passes the wait for buffered output down to the raw
            // socket, which a peer that stopped reading blocks on WRITE indefinitely. Closing
            // and cancelling the raw socket's context aborts that wait.
            socket.close()
            rawSocket.close()
            rawSocket.socketContext.cancel()
        },
    )
}
