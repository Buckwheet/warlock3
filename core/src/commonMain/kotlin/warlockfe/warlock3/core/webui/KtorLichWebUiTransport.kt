package warlockfe.warlock3.core.webui

import io.ktor.client.HttpClient
import io.ktor.client.plugins.websocket.webSocketSession
import io.ktor.websocket.CloseReason
import io.ktor.websocket.Frame
import io.ktor.websocket.WebSocketSession
import io.ktor.websocket.close
import io.ktor.websocket.readText
import io.ktor.websocket.send
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/**
 * A [LichWebUiTransport] that carries Lich WebUI messages over a WebSocket connection.
 *
 * The injected [HttpClient] must have the `WebSockets` plugin installed; this class never
 * constructs an engine itself so it can run on every platform from `commonMain`.
 */
class KtorLichWebUiTransport internal constructor(
    private val session: WebSocketSession,
    private val requestContext: Job? = null,
    private val closeTimeoutMillis: Long = CLOSE_TIMEOUT_MILLIS,
) : LichWebUiTransport {
    private val closeMutex = Mutex()
    private var closed = false

    override val incoming: Flow<String> =
        flow {
            for (frame in session.incoming) {
                if (frame is Frame.Text) {
                    emit(frame.readText())
                }
            }
        }

    override suspend fun send(text: String) {
        session.send(Frame.Text(text))
    }

    override suspend fun close() {
        // Claiming the close and sending the close frame must not be interrupted by caller
        // cancellation: Ktor swallows a failed send, and marking the transport closed would stop
        // any later call from retrying. The timeout still bounds the shielded network I/O, so a
        // peer that stops reading cannot make close (or the next close waiting on the mutex) hang.
        withContext(NonCancellable) {
            closeMutex.withLock {
                if (closed) {
                    return@withLock
                }
                closed = true
                val graceful =
                    withTimeoutOrNull(closeTimeoutMillis) {
                        try {
                            session.close(CloseReason(CloseReason.Codes.NORMAL, ""))
                        } catch (_: Exception) {
                            // The connection may already be closed; closing is best effort.
                        }
                        true
                    }
                if (graceful == null) {
                    val reason = CancellationException("Timed out closing WebSocket")
                    requestContext?.cancel(reason)
                    session.cancel(reason)
                }
            }
        }
    }

    companion object {
        /**
         * Opens a WebSocket connection to [url] using [httpClient], which must have the
         * `WebSockets` plugin installed.
         *
         * Cancelling this call cancels only the request started for this connection; the shared
         * [httpClient] stays open.
         */
        suspend fun open(
            httpClient: HttpClient,
            url: String,
        ): LichWebUiTransport {
            var requestContext: Job? = null
            val session =
                try {
                    httpClient.webSocketSession(urlString = url) {
                        // Ktor starts the request in the client's scope, not the caller's, so
                        // capture this request's own job to cancel the request on cancellation.
                        requestContext = executionContext
                    }
                } catch (e: CancellationException) {
                    requestContext?.cancel(CancellationException("WebSocket open was cancelled", e))
                    throw e
                }
            try {
                currentCoroutineContext().ensureActive()
            } catch (e: CancellationException) {
                requestContext?.cancel(e)
                session.cancel(e)
                throw e
            }
            return KtorLichWebUiTransport(session, requestContext)
        }

        private const val CLOSE_TIMEOUT_MILLIS = 5_000L
    }
}
