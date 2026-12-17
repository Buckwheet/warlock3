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
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * A [LichWebUiTransport] that carries Lich WebUI messages over a WebSocket connection.
 *
 * The injected [HttpClient] must have the `WebSockets` plugin installed; this class never
 * constructs an engine itself so it can run on every platform from `commonMain`.
 */
class KtorLichWebUiTransport internal constructor(
    private val session: WebSocketSession,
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
        closeMutex.withLock {
            if (closed) {
                return
            }
            closed = true
            try {
                session.close(CloseReason(CloseReason.Codes.NORMAL, ""))
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                // The connection may already be closed; closing is best effort.
            }
        }
    }

    companion object {
        /**
         * Opens a WebSocket connection to [url] using [httpClient], which must have the
         * `WebSockets` plugin installed.
         */
        suspend fun open(
            httpClient: HttpClient,
            url: String,
        ): LichWebUiTransport = KtorLichWebUiTransport(httpClient.webSocketSession(urlString = url))
    }
}
