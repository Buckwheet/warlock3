package warlockfe.warlock3.core.network

import io.ktor.network.tls.TLSConfigBuilder
import java.util.Base64
import javax.net.ssl.X509TrustManager
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * A pinned certificate narrows which CA is trusted; it must not disable TLS hostname verification.
 * Ktor only checks the certificate against the server name (and only sends SNI) when `serverName`
 * is set, so both branches have to set it to the host being dialed.
 */
class SocketHelpersTlsTest {
    private val host = "game.example.test"

    /** A throwaway self-signed certificate, used only to exercise the pinned-certificate path. */
    private val selfSignedCertificate: ByteArray =
        Base64
            .getMimeDecoder()
            .decode(
                """
                MIICvDCCAaQCCQDQPILPkOwVcDANBgkqhkiG9w0BAQsFADAfMR0wGwYDVQQDDBR3YXJsb2NrLXRl
                c3QuZXhhbXBsZTAgFw0yNjEyMTgxMzIzMjJaGA8yMTI2MTEyNDEzMjMyMlowHzEdMBsGA1UEAwwU
                d2FybG9jay10ZXN0LmV4YW1wbGUwggEiMA0GCSqGSIb3DQEBAQUAA4IBDwAwggEKAoIBAQDBqpHz
                1I//j1YypvhII6rDjAwYNMYQKYpzJiYSsMO9T1fIAinV9dpCbzEVAXTONGcCigd95J5W19lByWy7
                LPXAS5MhdBzT4WXr42o0EsB+tfvn9c/2LCimH6USfCFsamS/iLGy+uEjib+9lWOtwkpC9LiLfXgL
                BXri/SJxrSX582BU9tcX5EbjOG3JbqnhIMNcSQIKg+80kq9Tshw0hAE+UgjPTAeRj8PTvkel1Bht
                6q/qqKXi1Nw11ioVQLtwY/2LMlfvFCT8CKYW0jGmZSS70Tx+70OxJWAcngL489eeFwCFE1vS+/l5
                ZtcbiM+tW6vN6NLf5PhmhWTv7100toYrAgMBAAEwDQYJKoZIhvcNAQELBQADggEBAHG+ju1PTUWT
                RM+q4T6lBAjpDi0sFH6sY2TeB0/oOSUAsUXEn6Tl3LJN4az2aqlWyX/j5l9LFp9PD27/hbN5zoUn
                /7HFnP2Kp6xi3V+7nxNnbxibx+nyt5AvFee73FvyBwFFdEIJiNMUhRSuKvR9FtJEtdhM2XghUU2V
                SVK/+JtGBQXwvcQMfUEbMmd9W74v7gXxK5zxJ+GJU0DspiGtSDwBDYHHueQ9XMaBieNOy/j7SOEP
                YgRAz6fEeM/tz6m7UInwCHqskOa2vcHONvwqutJjN90qNNgoghJPw1p77hvpUXXcCYroYB2e6HD5
                EL/vUkk3vMjg6RXVVtcSOnNCSR0=
                """.trimIndent(),
            )

    @Test
    fun setsServerNameWithDefaultTrustManager() {
        val config = TLSConfigBuilder()

        configureTls(config, host, certificate = null)

        assertEquals(host, config.serverName)
        assertNull(config.trustManager)
    }

    @Test
    fun setsServerNameWithPinnedCertificate() {
        val config = TLSConfigBuilder()

        configureTls(config, host, certificate = selfSignedCertificate)

        assertEquals(host, config.serverName)
        assertNotNull(config.trustManager)
        assertTrue(config.trustManager is X509TrustManager)
    }
}
