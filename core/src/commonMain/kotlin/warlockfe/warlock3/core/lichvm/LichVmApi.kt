package warlockfe.warlock3.core.lichvm

import io.ktor.client.HttpClient
import io.ktor.client.plugins.HttpRedirect
import io.ktor.client.plugins.HttpTimeout
import io.ktor.client.plugins.expectSuccess
import io.ktor.client.plugins.pluginOrNull
import io.ktor.client.plugins.retry
import io.ktor.client.plugins.timeout
import io.ktor.client.request.bearerAuth
import io.ktor.client.request.request
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.http.encodeURLPathPart
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json

/**
 * Thin client for the Lich VM control plane (`/v1/sessions`). Session lifecycle, credential
 * persistence and the WebSocket connection live outside this class; it only issues authenticated
 * HTTP requests and maps responses to [LichVmResult].
 *
 * Bearer tokens are scoped to individual requests, and diagnostics never include credentials,
 * response bodies or raw exception messages.
 */
class LichVmApi(
    private val httpClient: HttpClient,
    baseUrl: String,
) {
    private val sessionsUrl = "${baseUrl.trimEnd('/')}/v1/sessions"

    init {
        require(httpClient.pluginOrNull(HttpRedirect) == null) {
            "LichVmApi requires an HttpClient with followRedirects disabled."
        }
        require(httpClient.pluginOrNull(HttpTimeout) != null) {
            "LichVmApi requires an HttpClient with the HttpTimeout plugin installed."
        }
    }

    private val json =
        Json {
            ignoreUnknownKeys = true
        }

    suspend fun createSession(controlToken: String): LichVmResult<LichVmCreatedSession> =
        execute(
            method = HttpMethod.Post,
            url = sessionsUrl,
            token = controlToken,
            successStatus = HttpStatusCode.Created,
        ) { body ->
            val session = json.decodeFromString<LichVmCreatedSession>(body)

            if (
                session.sessionId.isBlank() ||
                !SESSION_TOKEN.matches(session.token) ||
                session.wsUrl.isBlank()
            ) {
                LichVmResult.Error(INVALID_RESPONSE)
            } else {
                LichVmResult.Success(session)
            }
        }

    suspend fun getSession(
        sessionId: String,
        token: String,
    ): LichVmResult<LichVmSession> {
        if (!isValidSessionId(sessionId)) {
            return LichVmResult.Error(INVALID_SESSION_ID)
        }

        return execute(
            method = HttpMethod.Get,
            url = sessionUrl(sessionId),
            token = token,
            successStatus = HttpStatusCode.OK,
        ) { body ->
            val session = json.decodeFromString<LichVmSession>(body)

            if (session.sessionId != sessionId) {
                LichVmResult.Error(INVALID_RESPONSE)
            } else {
                LichVmResult.Success(session)
            }
        }
    }

    suspend fun deleteSession(
        sessionId: String,
        token: String,
    ): LichVmResult<Unit> {
        if (!isValidSessionId(sessionId)) {
            return LichVmResult.Error(INVALID_SESSION_ID)
        }

        val result =
            execute(
                method = HttpMethod.Delete,
                url = sessionUrl(sessionId),
                token = token,
                successStatus = HttpStatusCode.OK,
            ) { body ->
                val response = json.decodeFromString<LichVmDeleteResponse>(body)

                if (
                    response.status != "destroyed" ||
                    response.sessionId != sessionId
                ) {
                    LichVmResult.Error(INVALID_RESPONSE)
                } else {
                    LichVmResult.Success(Unit)
                }
            }

        return when (result) {
            LichVmResult.NotFound -> LichVmResult.Success(Unit)
            else -> result
        }
    }

    private fun isValidSessionId(sessionId: String): Boolean = sessionId.isNotBlank() && sessionId != "." && sessionId != ".."

    private fun sessionUrl(sessionId: String): String = "$sessionsUrl/${sessionId.encodeURLPathPart()}"

    private suspend fun <T> execute(
        method: HttpMethod,
        url: String,
        token: String,
        successStatus: HttpStatusCode,
        decode: (String) -> LichVmResult<T>,
    ): LichVmResult<T> {
        if (token.isBlank()) {
            return LichVmResult.Unauthorized
        }

        return try {
            val response =
                httpClient.request(url) {
                    this.method = method
                    expectSuccess = false
                    bearerAuth(token)

                    if (method == HttpMethod.Post) {
                        // Creating a Machine is not idempotent: an inherited retry policy must not
                        // resend this request after a 502 or a transport failure.
                        retry {
                            noRetry()
                        }
                        timeout {
                            requestTimeoutMillis = CREATE_TIMEOUT_MS
                            socketTimeoutMillis = CREATE_TIMEOUT_MS
                        }
                    }
                }

            when (response.status) {
                successStatus -> {
                    decode(response.bodyAsText())
                }

                HttpStatusCode.Unauthorized -> {
                    LichVmResult.Unauthorized
                }

                HttpStatusCode.NotFound -> {
                    if (method == HttpMethod.Post) {
                        LichVmResult.Error(errorMessage(response, token))
                    } else {
                        LichVmResult.NotFound
                    }
                }

                HttpStatusCode.ServiceUnavailable -> {
                    if (method == HttpMethod.Post) {
                        LichVmResult.Disabled
                    } else {
                        LichVmResult.Unavailable(
                            errorMessage(response, token),
                            HttpStatusCode.ServiceUnavailable.value,
                        )
                    }
                }

                HttpStatusCode.BadGateway,
                HttpStatusCode.GatewayTimeout,
                -> {
                    LichVmResult.Unavailable(
                        errorMessage(response, token),
                        response.status.value,
                    )
                }

                else -> {
                    LichVmResult.Error(errorMessage(response, token))
                }
            }
        } catch (exception: CancellationException) {
            throw exception
        } catch (_: SerializationException) {
            LichVmResult.Error(INVALID_RESPONSE)
        } catch (_: Exception) {
            LichVmResult.Error(NETWORK_ERROR)
        }
    }

    private suspend fun errorMessage(
        response: HttpResponse,
        token: String,
    ): String {
        val fallback = "Lich VM request failed (HTTP ${response.status.value})."

        val message =
            try {
                json
                    .decodeFromString<LichVmErrorResponse>(
                        response.bodyAsText(),
                    ).error
            } catch (_: SerializationException) {
                return fallback
            }

        return redact(message, token)
            .replace(LINE_BREAKS, " ")
            .trim()
            .take(MAX_ERROR_LENGTH)
            .ifBlank { fallback }
    }

    /**
     * Replaces every span of the original message that can carry a credential, merging spans that
     * overlap so replacing one cannot break the match for another and leave the remainder visible.
     */
    private fun redact(
        message: String,
        token: String,
    ): String {
        val spans = mutableListOf<IntRange>()
        if (token.isNotEmpty()) {
            var index = message.indexOf(token)
            while (index >= 0) {
                spans += index until index + token.length
                index = message.indexOf(token, index + token.length)
            }
        }
        BEARER_TOKEN.findAll(message).forEach { spans += it.range }
        HEX_TOKEN.findAll(message).forEach { spans += it.range }
        if (spans.isEmpty()) return message

        val merged = mutableListOf<IntRange>()
        for (span in spans.sortedBy { it.first }) {
            val previous = merged.lastOrNull()
            if (previous != null && span.first <= previous.last + 1) {
                merged[merged.lastIndex] = previous.first..maxOf(previous.last, span.last)
            } else {
                merged += span
            }
        }

        return buildString(message.length) {
            var cursor = 0
            for (span in merged) {
                append(message, cursor, span.first)
                append(REDACTED)
                cursor = span.last + 1
            }
            append(message, cursor, message.length)
        }
    }

    private companion object {
        const val CREATE_TIMEOUT_MS = 120_000L
        const val MAX_ERROR_LENGTH = 512
        const val INVALID_RESPONSE = "Invalid response from Lich VM service."
        const val INVALID_SESSION_ID = "Invalid Lich VM session identifier."
        const val NETWORK_ERROR = "Unable to reach Lich VM service."
        const val REDACTED = "[redacted]"

        val SESSION_TOKEN = Regex("[a-fA-F0-9]{64}")

        // Matches a whole contiguous run, not 64-character chunks: a token adjacent to other hex
        // text would otherwise leave its tail past the chunk boundary in the diagnostic.
        val HEX_TOKEN = Regex("[a-fA-F0-9]{64,}")
        val BEARER_TOKEN = Regex("""(?i)Bearer\s+\S+""")
        val LINE_BREAKS = Regex("""[\r\n]+""")
    }
}
