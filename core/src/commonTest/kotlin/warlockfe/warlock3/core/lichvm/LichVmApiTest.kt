package warlockfe.warlock3.core.lichvm

import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.MockRequestHandler
import io.ktor.client.engine.mock.respond
import io.ktor.client.plugins.HttpRequestRetry
import io.ktor.client.plugins.HttpTimeout
import io.ktor.client.plugins.HttpTimeoutCapability
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.http.content.OutgoingContent
import io.ktor.http.headersOf
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class LichVmApiTest {
    @Test
    fun createSessionReturnsCredentialsAndMachineMetadata() =
        runTest {
            withApi(
                handler = { request ->
                    assertEquals(HttpMethod.Post, request.method)
                    assertEquals(
                        "$BASE_URL/v1/sessions",
                        request.url.toString(),
                    )
                    assertEquals(
                        "Bearer $CONTROL_TOKEN",
                        request.headers[HttpHeaders.Authorization],
                    )
                    assertIs<OutgoingContent.NoContent>(request.body)

                    respond(
                        content = CREATED_JSON,
                        status = HttpStatusCode.Created,
                        headers = JSON_HEADERS,
                    )
                },
            ) { api ->
                val result = api.createSession(CONTROL_TOKEN)
                val session =
                    assertIs<LichVmResult.Success<LichVmCreatedSession>>(
                        result,
                    ).value

                assertEquals(SESSION_ID, session.sessionId)
                assertEquals(SESSION_TOKEN, session.token)
                assertEquals(WS_URL, session.wsUrl)
                assertEquals("machine-123", session.machineId)
                assertEquals("iad", session.region)
                assertEquals(CREATED_AT, session.createdAt)

                assertNoSecrets(session)
                assertNoSecrets(result)
            }
        }

    @Test
    fun createSessionNormalizesTrailingSlashes() =
        runTest {
            withApi(
                baseUrl = "$BASE_URL///",
                handler = { request ->
                    assertEquals(
                        "$BASE_URL/v1/sessions",
                        request.url.toString(),
                    )

                    respond(
                        content = CREATED_JSON,
                        status = HttpStatusCode.Created,
                    )
                },
            ) { api ->
                assertIs<LichVmResult.Success<*>>(
                    api.createSession(CONTROL_TOKEN),
                )
            }
        }

    @Test
    fun createSessionReturnsUnauthorizedForInvalidControlToken() =
        runTest {
            withResponse(
                status = HttpStatusCode.Unauthorized,
                body = """{"error":"invalid token"}""",
            ) { api ->
                assertEquals(
                    LichVmResult.Unauthorized,
                    api.createSession(CONTROL_TOKEN),
                )
            }
        }

    @Test
    fun createSessionReturnsDisabledWhenControlApiIsDisabled() =
        runTest {
            withResponse(
                status = HttpStatusCode.ServiceUnavailable,
                body = """{"error":"control API disabled"}""",
            ) { api ->
                assertEquals(
                    LichVmResult.Disabled,
                    api.createSession(CONTROL_TOKEN),
                )
            }
        }

    @Test
    fun createSessionReturnsUnavailableForProvisioningFailures() =
        runTest {
            val statuses =
                listOf(
                    HttpStatusCode.BadGateway,
                    HttpStatusCode.GatewayTimeout,
                )

            for (status in statuses) {
                withResponse(
                    status = status,
                    body = """{"error":"agent health timeout"}""",
                ) { api ->
                    val result =
                        assertIs<LichVmResult.Unavailable>(
                            api.createSession(CONTROL_TOKEN),
                        )

                    assertEquals("agent health timeout", result.message)
                }
            }
        }

    @Test
    fun getSessionAcceptsSessionOrControlToken() =
        runTest {
            for (token in listOf(SESSION_TOKEN, CONTROL_TOKEN)) {
                withApi(
                    handler = { request ->
                        assertEquals(HttpMethod.Get, request.method)
                        assertEquals(
                            "$BASE_URL/v1/sessions/$SESSION_ID",
                            request.url.toString(),
                        )
                        assertEquals(
                            "Bearer $token",
                            request.headers[HttpHeaders.Authorization],
                        )

                        respond(
                            content = SESSION_JSON,
                            status = HttpStatusCode.OK,
                            headers = JSON_HEADERS,
                        )
                    },
                ) { api ->
                    val result =
                        assertIs<LichVmResult.Success<LichVmSession>>(
                            api.getSession(SESSION_ID, token),
                        )

                    assertEquals(SESSION_ID, result.value.sessionId)
                    assertEquals("ready", result.value.state)
                    assertEquals("machine-123", result.value.machineId)
                    assertEquals("iad", result.value.region)
                    assertEquals(CREATED_AT, result.value.createdAt)
                }
            }
        }

    @Test
    fun getSessionAcceptsAttachedState() =
        runTest {
            withResponse(
                status = HttpStatusCode.OK,
                body = SESSION_JSON.replace("ready", "attached"),
            ) { api ->
                val result =
                    assertIs<LichVmResult.Success<LichVmSession>>(
                        api.getSession(SESSION_ID, SESSION_TOKEN),
                    )

                assertEquals("attached", result.value.state)
            }
        }

    @Test
    fun getSessionReturnsNotFoundForExpiredSession() =
        runTest {
            withResponse(
                status = HttpStatusCode.NotFound,
                body = """{"error":"session not found"}""",
            ) { api ->
                assertEquals(
                    LichVmResult.NotFound,
                    api.getSession(SESSION_ID, SESSION_TOKEN),
                )
            }
        }

    @Test
    fun deleteSessionReturnsSuccessWhenDestroyed() =
        runTest {
            withApi(
                handler = { request ->
                    assertEquals(HttpMethod.Delete, request.method)
                    assertEquals(
                        "$BASE_URL/v1/sessions/$SESSION_ID",
                        request.url.toString(),
                    )
                    assertEquals(
                        "Bearer $SESSION_TOKEN",
                        request.headers[HttpHeaders.Authorization],
                    )

                    respond(
                        content = DELETE_JSON,
                        status = HttpStatusCode.OK,
                        headers = JSON_HEADERS,
                    )
                },
            ) { api ->
                assertEquals(
                    LichVmResult.Success(Unit),
                    api.deleteSession(SESSION_ID, SESSION_TOKEN),
                )
            }
        }

    @Test
    fun deleteSessionTreatsNotFoundAsSuccess() =
        runTest {
            withResponse(
                status = HttpStatusCode.NotFound,
                body = """{"error":"already destroyed"}""",
            ) { api ->
                assertEquals(
                    LichVmResult.Success(Unit),
                    api.deleteSession(SESSION_ID, CONTROL_TOKEN),
                )
            }
        }

    @Test
    fun getAndDeleteDoNotTreatUnauthorizedAsNotFound() =
        runTest {
            withResponse(
                status = HttpStatusCode.Unauthorized,
                body = """{"error":"invalid session token"}""",
            ) { api ->
                assertEquals(
                    LichVmResult.Unauthorized,
                    api.getSession(SESSION_ID, SESSION_TOKEN),
                )
                assertEquals(
                    LichVmResult.Unauthorized,
                    api.deleteSession(SESSION_ID, SESSION_TOKEN),
                )
            }
        }

    @Test
    fun malformedSuccessResponsesReturnErrors() =
        runTest {
            withResponse(
                status = HttpStatusCode.Created,
                body = "{malformed",
            ) { api ->
                assertIs<LichVmResult.Error>(
                    api.createSession(CONTROL_TOKEN),
                )
            }

            withResponse(
                status = HttpStatusCode.OK,
                body = "{malformed",
            ) { api ->
                assertIs<LichVmResult.Error>(
                    api.getSession(SESSION_ID, SESSION_TOKEN),
                )
                assertIs<LichVmResult.Error>(
                    api.deleteSession(SESSION_ID, SESSION_TOKEN),
                )
            }
        }

    @Test
    fun createSessionRejectsMissingRequiredFields() =
        runTest {
            withResponse(
                status = HttpStatusCode.Created,
                body = """{"session_id":"$SESSION_ID"}""",
            ) { api ->
                assertIs<LichVmResult.Error>(
                    api.createSession(CONTROL_TOKEN),
                )
            }
        }

    @Test
    fun createSessionRejectsInvalidSessionToken() =
        runTest {
            withResponse(
                status = HttpStatusCode.Created,
                body = CREATED_JSON.replace(SESSION_TOKEN, "invalid"),
            ) { api ->
                assertIs<LichVmResult.Error>(
                    api.createSession(CONTROL_TOKEN),
                )
            }
        }

    @Test
    fun unexpectedCreateSuccessStatusIsNotAccepted() =
        runTest {
            withResponse(
                status = HttpStatusCode.OK,
                body = CREATED_JSON,
            ) { api ->
                assertIs<LichVmResult.Error>(
                    api.createSession(CONTROL_TOKEN),
                )
            }
        }

    @Test
    fun deleteSessionRejectsUnexpectedDestroyStatus() =
        runTest {
            withResponse(
                status = HttpStatusCode.OK,
                body = DELETE_JSON.replace("destroyed", "pending"),
            ) { api ->
                assertIs<LichVmResult.Error>(
                    api.deleteSession(SESSION_ID, SESSION_TOKEN),
                )
            }
        }

    @Test
    fun nonJsonErrorUsesHttpStatusWithoutExposingResponseBody() =
        runTest {
            withResponse(
                status = HttpStatusCode.InternalServerError,
                body = "<html>$CONTROL_TOKEN</html>",
            ) { api ->
                val result =
                    assertIs<LichVmResult.Error>(
                        api.createSession(CONTROL_TOKEN),
                    )

                assertTrue(result.message.contains("500"))
                assertNoSecrets(result)
            }
        }

    @Test
    fun networkExceptionReturnsSafeError() =
        runTest {
            withApi(
                handler = {
                    throw IllegalStateException(
                        "Connection failed: Bearer $CONTROL_TOKEN",
                    )
                },
            ) { api ->
                val result =
                    assertIs<LichVmResult.Error>(
                        api.createSession(CONTROL_TOKEN),
                    )

                assertEquals(
                    "Unable to reach Lich VM service.",
                    result.message,
                )
                assertNoSecrets(result)
            }
        }

    @Test
    fun serverDiagnosticsDoNotExposeCredentials() =
        runTest {
            withResponse(
                status = HttpStatusCode.BadGateway,
                body =
                    """
                    {
                      "error": "Failed: Bearer $CONTROL_TOKEN $SESSION_TOKEN"
                    }
                    """.trimIndent(),
            ) { api ->
                val result =
                    assertIs<LichVmResult.Unavailable>(
                        api.createSession(CONTROL_TOKEN),
                    )

                assertTrue(result.message.contains("Failed"))
                assertNoSecrets(result)
            }
        }

    @Test
    fun serverDiagnosticsMergeOverlappingSecretSpans() =
        runTest {
            // The supplied token is a prefix of the 64-character hex token: replacing it first
            // would split the hex match and leave the token's tail in the diagnostic.
            val shortToken = SESSION_TOKEN.take(8)
            withResponse(
                status = HttpStatusCode.BadGateway,
                body = """{"error":"failed $SESSION_TOKEN"}""",
            ) { api ->
                val result =
                    assertIs<LichVmResult.Unavailable>(
                        api.createSession(shortToken),
                    )

                assertTrue(result.message.contains("failed"))
                assertFalse(result.message.contains(shortToken))
                assertFalse(result.message.contains(SESSION_TOKEN.drop(shortToken.length)))
                assertNoSecrets(result)
            }

            // The supplied token overlaps the bearer credential it appears in: replacing it first
            // would break the bearer match and leave the rest of the credential visible.
            withResponse(
                status = HttpStatusCode.BadGateway,
                body = """{"error":"failed Bearer secret-value"}""",
            ) { api ->
                val result =
                    assertIs<LichVmResult.Unavailable>(
                        api.createSession("Bearer"),
                    )

                assertTrue(result.message.contains("failed"))
                assertFalse(result.message.contains("secret-value"))
                assertFalse(result.message.contains("Bearer", ignoreCase = true))
            }
        }

    @Test
    fun serverDiagnosticsRedactEntireContiguousHexRun() =
        runTest {
            // The other token follows hex text immediately: a 64-character chunk match would
            // consume the prefix and the token's head, leaving its tail in the diagnostic.
            val hexPrefix = "deadbeef"
            val otherToken = "fedcba9876543210".repeat(4)
            val tail = otherToken.takeLast(16)
            withResponse(
                status = HttpStatusCode.BadGateway,
                body = """{"error":"failed $hexPrefix$otherToken"}""",
            ) { api ->
                val result =
                    assertIs<LichVmResult.Unavailable>(
                        api.createSession(CONTROL_TOKEN),
                    )

                assertTrue(result.message.contains("failed"))
                assertFalse(result.message.contains(tail))
                assertFalse(result.message.contains(otherToken))
                assertFalse(result.message.contains(hexPrefix))
            }
        }

    @Test
    fun redirectEnabledClientIsRejected() {
        val client =
            HttpClient(MockEngine { respond("", HttpStatusCode.OK) }) {
                followRedirects = true
                install(HttpTimeout) {
                    requestTimeoutMillis = 30_000L
                }
            }

        try {
            assertFailsWith<IllegalArgumentException> {
                LichVmApi(
                    httpClient = client,
                    baseUrl = BASE_URL,
                )
            }
        } finally {
            client.close()
        }
    }

    @Test
    fun clientWithoutHttpTimeoutIsRejected() {
        val client =
            HttpClient(MockEngine { respond("", HttpStatusCode.OK) }) {
                followRedirects = false
            }

        try {
            assertFailsWith<IllegalArgumentException> {
                LichVmApi(
                    httpClient = client,
                    baseUrl = BASE_URL,
                )
            }
        } finally {
            client.close()
        }
    }

    @Test
    fun createSessionIgnoresInheritedRetryPolicy() =
        runTest {
            val scenarios =
                listOf(
                    HttpStatusCode.BadGateway to """{"error":"agent health timeout"}""",
                    null to "",
                )
            for ((failureStatus, failureBody) in scenarios) {
                var requestCount = 0
                val client =
                    HttpClient(
                        MockEngine {
                            requestCount++
                            if (failureStatus != null) {
                                respond(
                                    content = failureBody,
                                    status = failureStatus,
                                    headers = JSON_HEADERS,
                                )
                            } else {
                                throw IllegalStateException("connection reset")
                            }
                        },
                    ) {
                        followRedirects = false
                        expectSuccess = true
                        install(HttpTimeout) {
                            requestTimeoutMillis = 30_000L
                            socketTimeoutMillis = 30_000L
                        }
                        install(HttpRequestRetry) {
                            retryIf(maxRetries = 2) { _, response -> response.status == HttpStatusCode.BadGateway }
                            retryOnExceptionIf(maxRetries = 2) { _, _ -> true }
                            constantDelay(1L, 1L)
                        }
                    }
                try {
                    val api =
                        LichVmApi(
                            httpClient = client,
                            baseUrl = BASE_URL,
                        )
                    val result = api.createSession(CONTROL_TOKEN)
                    if (failureStatus != null) {
                        assertEquals(
                            "agent health timeout",
                            assertIs<LichVmResult.Unavailable>(result).message,
                        )
                    } else {
                        assertEquals(
                            "Unable to reach Lich VM service.",
                            assertIs<LichVmResult.Error>(result).message,
                        )
                    }
                    assertEquals(1, requestCount)
                } finally {
                    client.close()
                }
            }
        }

    @Test
    fun blankTokenDoesNotSendRequest() =
        runTest {
            var requestCount = 0

            withApi(
                handler = {
                    requestCount++
                    respond("", HttpStatusCode.InternalServerError)
                },
            ) { api ->
                assertEquals(
                    LichVmResult.Unauthorized,
                    api.createSession("  "),
                )
                assertEquals(0, requestCount)
            }
        }

    @Test
    fun invalidSessionIdsDoNotSendRequests() =
        runTest {
            var requestCount = 0

            withApi(
                handler = {
                    requestCount++
                    respond("", HttpStatusCode.InternalServerError)
                },
            ) { api ->
                for (sessionId in listOf("", "  ", ".", "..")) {
                    assertIs<LichVmResult.Error>(
                        api.getSession(sessionId, SESSION_TOKEN),
                    )
                    assertIs<LichVmResult.Error>(
                        api.deleteSession(sessionId, SESSION_TOKEN),
                    )
                }
                assertEquals(0, requestCount)
            }
        }

    @Test
    fun cancellationIsNotConvertedToNetworkError() =
        runTest {
            withApi(
                handler = {
                    throw CancellationException("Cancelled")
                },
            ) { api ->
                assertFailsWith<CancellationException> {
                    api.createSession(CONTROL_TOKEN)
                }
            }
        }

    @Test
    fun createSessionOverridesShortDefaultTimeout() =
        runTest {
            withApi(
                handler = { request ->
                    val timeout =
                        assertNotNull(
                            request.getCapabilityOrNull(HttpTimeoutCapability),
                        )

                    assertTrue(
                        assertNotNull(timeout.requestTimeoutMillis) >= 90_000L,
                    )
                    assertTrue(
                        assertNotNull(timeout.socketTimeoutMillis) >= 90_000L,
                    )

                    respond(
                        content = CREATED_JSON,
                        status = HttpStatusCode.Created,
                        headers = JSON_HEADERS,
                    )
                },
            ) { api ->
                assertIs<LichVmResult.Success<*>>(
                    api.createSession(CONTROL_TOKEN),
                )
            }
        }

    private suspend fun withResponse(
        status: HttpStatusCode,
        body: String,
        block: suspend (LichVmApi) -> Unit,
    ) {
        withApi(
            handler = {
                respond(
                    content = body,
                    status = status,
                    headers = JSON_HEADERS,
                )
            },
            block = block,
        )
    }

    private suspend fun withApi(
        baseUrl: String = BASE_URL,
        handler: MockRequestHandler,
        block: suspend (LichVmApi) -> Unit,
    ) {
        val client =
            HttpClient(MockEngine(handler)) {
                followRedirects = false
                expectSuccess = true

                install(HttpTimeout) {
                    requestTimeoutMillis = 30_000L
                    socketTimeoutMillis = 30_000L
                }
            }

        try {
            block(
                LichVmApi(
                    httpClient = client,
                    baseUrl = baseUrl,
                ),
            )
        } finally {
            client.close()
        }
    }

    private fun assertNoSecrets(value: Any) {
        val output = value.toString()

        assertFalse(output.contains(CONTROL_TOKEN))
        assertFalse(output.contains(SESSION_TOKEN))
        assertFalse(output.contains("Bearer ", ignoreCase = true))
    }

    private companion object {
        const val BASE_URL = "https://example.test/custom-prefix"
        const val CONTROL_TOKEN = "test-control-credential"
        const val SESSION_ID = "session-123"
        const val SESSION_TOKEN =
            "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef"
        const val CREATED_AT = "2026-01-01T12:00:00Z"
        const val WS_URL =
            "wss://example.test/v1/sessions/session-123/ws"

        val JSON_HEADERS =
            headersOf(
                HttpHeaders.ContentType,
                ContentType.Application.Json.toString(),
            )

        val CREATED_JSON =
            """
            {
              "session_id": "$SESSION_ID",
              "token": "$SESSION_TOKEN",
              "ws_url": "$WS_URL",
              "machine_id": "machine-123",
              "region": "iad",
              "created_at": "$CREATED_AT",
              "future_field": true
            }
            """.trimIndent()

        val SESSION_JSON =
            """
            {
              "session_id": "$SESSION_ID",
              "state": "ready",
              "machine_id": "machine-123",
              "region": "iad",
              "created_at": "$CREATED_AT",
              "future_field": 42
            }
            """.trimIndent()

        val DELETE_JSON =
            """
            {
              "status": "destroyed",
              "session_id": "$SESSION_ID"
            }
            """.trimIndent()
    }
}
