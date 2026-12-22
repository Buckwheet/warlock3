package warlockfe.warlock3.wrayth.network

import co.touchlab.kermit.Logger
import io.ktor.client.HttpClient
import io.ktor.client.plugins.websocket.DefaultClientWebSocketSession
import io.ktor.client.request.bearerAuth
import io.ktor.client.request.prepareRequest
import io.ktor.client.request.url
import io.ktor.utils.io.ByteChannel
import io.ktor.utils.io.availableForRead
import io.ktor.utils.io.writeFully
import io.ktor.websocket.Frame
import io.ktor.websocket.WebSocketSession
import io.ktor.websocket.close
import io.ktor.websocket.readText
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.ClosedSendChannelException
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.io.IOException
import warlockfe.warlock3.core.client.WarlockSocket
import warlockfe.warlock3.core.lichvm.LichVmChannel
import warlockfe.warlock3.core.lichvm.LichVmControl
import warlockfe.warlock3.core.lichvm.LichVmProtocol
import warlockfe.warlock3.core.lichvm.LichVmStartRequest
import warlockfe.warlock3.core.util.encodeWindows1252
import kotlin.concurrent.Volatile
import kotlin.concurrent.atomics.AtomicBoolean
import kotlin.concurrent.atomics.ExperimentalAtomicApi

class LichVmException(
    message: String,
) : Exception(message)

/**
 * A [WarlockSocket] for the Lich MicroVM agent's WebSocket protocol (v1).
 *
 * A single coroutine reads the WebSocket: text frames are agent control messages and binary
 * frames are channel-tagged game or log bytes. Game bytes are written to a continuous channel, so
 * frame boundaries are not message boundaries and Windows-1252 survives the trip untouched. Log
 * bytes go only to [onLog], never into the game stream.
 *
 * The socket is returned only after the agent acknowledges startup with `started`. A local
 * [close] marks the socket closed immediately and sends a best-effort `stop` before closing the
 * WebSocket; a peer `exit` or close ends the game stream without reporting the socket as locally
 * closed, so the client notices EOF and disconnects normally. An agent `error` after startup ends
 * the game stream with that sanitized failure instead of a clean EOF.
 */
@OptIn(ExperimentalAtomicApi::class)
class LichVmSocket private constructor(
    private val session: WebSocketSession,
    private val attemptJob: Job,
    private val requestId: String,
    private val secrets: List<String>,
    private val onLog: (String) -> Unit,
) : WarlockSocket {
    private val gameStream = ByteChannel(autoFlush = true)
    private val buffer = ByteArray(4096)
    private val started = CompletableDeferred<Unit>()
    private val locallyClosed = CompletableDeferred<Unit>()
    private val writeMutex = Mutex()
    private val cleanupClaimed = AtomicBoolean(false)
    private val channelFinalized = AtomicBoolean(false)
    private val closeScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    @Volatile
    private var reader: Job? = null

    override val isClosed: Boolean
        get() = locallyClosed.isCompleted

    override suspend fun connect(
        host: String,
        port: Int,
    ): Unit = throw UnsupportedOperationException("Connect a LichVmSocket with LichVmSocket.connect()")

    override suspend fun readLine(): String? = gameStream.readWindows1252Line()

    override suspend fun readAvailable(min: Int): String? = gameStream.readWindows1252Available(buffer, min)

    override fun ready(): Boolean = gameStream.availableForRead > 0

    override suspend fun write(text: String) {
        writeBytes(text.encodeWindows1252())
    }

    internal suspend fun writeBytes(bytes: ByteArray) {
        writeMutex.withLock {
            if (locallyClosed.isCompleted) throw IOException("Socket is closed")
            val payload = stripCommandPrefix(bytes)
            try {
                session.send(
                    Frame.Binary(
                        fin = true,
                        data = LichVmProtocol.encodeGame(payload),
                    ),
                )
                session.flush()
            } catch (e: ClosedSendChannelException) {
                throw IOException("Socket is closed", e)
            }
        }
    }

    override fun close() {
        if (!locallyClosed.complete(Unit)) {
            return
        }
        closeScope.launch {
            try {
                withContext(NonCancellable) {
                    try {
                        withTimeoutOrNull(CLOSE_TIMEOUT_MS) {
                            writeMutex.withLock {
                                session.send(Frame.Text(LichVmProtocol.STOP))
                                session.flush()
                            }
                        }
                    } catch (_: Exception) {
                        // The agent may already have disconnected.
                    } finally {
                        cleanup(cancelReader = true)
                    }
                }
            } finally {
                closeScope.cancel()
            }
        }
    }

    private suspend fun cleanup(
        cancelReader: Boolean,
        fromReader: Boolean = false,
    ) {
        if (!cleanupClaimed.compareAndSet(false, true)) return
        withContext(NonCancellable) {
            if (cancelReader) reader?.cancel()
            val readerJob = reader
            if (!fromReader && readerJob != null) {
                // The reader owns the channel's final flush and close; let it finish after its
                // cancellation so no other coroutine touches the channel while it is writing.
                withTimeoutOrNull(CLOSE_TIMEOUT_MS) { readerJob.join() }
            }
            // A reader that never started (or never finished in time) cannot finalize the channel.
            finalizeGameStream(null)
            try {
                withTimeoutOrNull(CLOSE_TIMEOUT_MS) {
                    session.close()
                }
            } catch (_: Exception) {
                // The connection may already be unavailable.
            }
            session.coroutineContext[Job]?.cancel()
            attemptJob.cancel()
        }
    }

    private fun finalizeGameStream(failure: Throwable?) {
        if (!channelFinalized.compareAndSet(false, true)) return
        if (failure != null) {
            gameStream.cancel(failure)
        } else {
            gameStream.close()
        }
    }

    private suspend fun receiveFrames() {
        var failure: Throwable? = null
        try {
            for (frame in session.incoming) {
                when (frame) {
                    is Frame.Text -> {
                        if (!handleControl(frame.readText())) {
                            break
                        }
                    }

                    is Frame.Binary -> {
                        handleBinary(frame.data)
                    }

                    is Frame.Close -> {
                        break
                    }

                    else -> {
                        Unit
                    }
                }
            }
        } catch (exception: CancellationException) {
            throw exception
        } catch (exception: Exception) {
            val error =
                when (exception) {
                    is LichVmException -> {
                        exception
                    }

                    else -> {
                        LichVmException(
                            "Lich MicroVM connection failed",
                        )
                    }
                }
            failure = error
            if (!started.completeExceptionally(error)) {
                logger.d { "Lich MicroVM stream failed: ${error.message}" }
            }
        } finally {
            started.completeExceptionally(
                LichVmException(
                    "Lich MicroVM disconnected before startup",
                ),
            )
            finalizeGameStream(failure)
            cleanup(cancelReader = false, fromReader = true)
        }
    }

    private fun handleControl(text: String): Boolean {
        val control =
            try {
                LichVmProtocol.decodeControl(text)
            } catch (_: Exception) {
                throw LichVmException("Lich MicroVM sent an invalid control message")
            }

        when (control) {
            is LichVmControl.Started -> {
                if (control.requestId != null && control.requestId != requestId) {
                    return true
                }

                started.complete(Unit)
            }

            is LichVmControl.Error -> {
                throw LichVmException(
                    redactSecrets(control.message, secrets),
                )
            }

            is LichVmControl.Exit -> {
                return false
            }

            LichVmControl.Unknown -> {
                Unit
            }
        }

        return true
    }

    private suspend fun handleBinary(bytes: ByteArray) {
        val message = LichVmProtocol.decodeBinary(bytes) ?: return

        if (message.payload.isEmpty()) {
            return
        }

        when (message.channel) {
            LichVmChannel.GAME -> {
                if (!started.isCompleted) {
                    throw LichVmException(
                        "Game data received before agent startup",
                    )
                }

                gameStream.writeFully(message.payload)
            }

            LichVmChannel.LOG -> {
                val text = redactSecrets(message.payload.decodeToString(), secrets)
                try {
                    onLog(text)
                } catch (e: Exception) {
                    // A diagnostic sink must not take the game connection down with it.
                    logger.d(e) { "Lich MicroVM log callback failed" }
                }
            }
        }
    }

    companion object {
        private val logger = Logger.withTag("LichVmSocket")

        private const val START_TIMEOUT_MS = 30_000L
        private const val CLOSE_TIMEOUT_MS = 2_000L

        suspend fun connect(
            client: HttpClient,
            scope: CoroutineScope,
            wsUrl: String,
            sessionToken: String,
            request: LichVmStartRequest,
            onLog: (String) -> Unit = {},
        ): LichVmSocket {
            var attemptJob: Job? = null
            var socket: LichVmSocket? = null
            try {
                val result =
                    withTimeout(START_TIMEOUT_MS) {
                        scope.coroutineContext.ensureActive()
                        val job = SupervisorJob(scope.coroutineContext[Job])
                        attemptJob = job
                        val attemptScope = CoroutineScope(scope.coroutineContext + job)
                        val sessionDeferred = CompletableDeferred<WebSocketSession>()
                        job.invokeOnCompletion { cause ->
                            if (cause != null) {
                                sessionDeferred.cancel(
                                    CancellationException("Lich MicroVM connection cancelled", cause),
                                )
                            }
                        }
                        // The upgrade runs in this attempt's scope, not the shared client's, so
                        // cancelling startup cancels the HTTP request instead of leaking it.
                        attemptScope.launch {
                            try {
                                val statement =
                                    client.prepareRequest {
                                        url(wsUrl)
                                        bearerAuth(sessionToken)
                                    }
                                statement.body<DefaultClientWebSocketSession, Unit> { session ->
                                    val completed = CompletableDeferred<Unit>()
                                    session.outgoing.invokeOnClose { cause ->
                                        if (cause == null) {
                                            completed.complete(Unit)
                                        } else {
                                            completed.completeExceptionally(cause)
                                        }
                                    }
                                    sessionDeferred.complete(session)
                                    completed.await()
                                }
                            } catch (cause: CancellationException) {
                                sessionDeferred.completeExceptionally(cause)
                                throw cause
                            } catch (_: Throwable) {
                                sessionDeferred.completeExceptionally(
                                    LichVmException("Lich MicroVM WebSocket upgrade failed"),
                                )
                            }
                        }

                        val session = sessionDeferred.await()
                        scope.coroutineContext.ensureActive()

                        val created =
                            LichVmSocket(
                                session = session,
                                attemptJob = job,
                                requestId = request.requestId,
                                secrets = buildSecrets(sessionToken, request),
                                onLog = onLog,
                            )
                        socket = created
                        created.reader =
                            attemptScope.launch {
                                created.receiveFrames()
                            }

                        session.send(
                            Frame.Text(
                                LichVmProtocol.encodeStart(request),
                            ),
                        )

                        created.started.await()
                        created
                    }
                // Ownership has transferred; cleanup below must not touch a live socket.
                socket = null
                attemptJob = null
                return result
            } catch (exception: Throwable) {
                withContext(NonCancellable) {
                    socket?.let { created ->
                        try {
                            created.cleanup(cancelReader = true)
                        } catch (_: Exception) {
                        }
                    }
                    attemptJob?.cancel()
                }
                throw exception
            }
        }
    }
}

internal fun stripCommandPrefix(bytes: ByteArray): ByteArray {
    if (
        bytes.size >= 3 &&
        bytes[0] == '<'.code.toByte() &&
        bytes[1] == 'c'.code.toByte() &&
        bytes[2] == '>'.code.toByte()
    ) {
        return bytes.copyOfRange(3, bytes.size)
    }

    return bytes
}

private fun buildSecrets(
    sessionToken: String,
    request: LichVmStartRequest,
): List<String> =
    buildList {
        add(sessionToken)
        request.characters.forEach { character ->
            character.sal.forEach { entry ->
                if (entry.substringBefore('=').trim().equals("KEY", ignoreCase = true)) {
                    entry
                        .substringAfter('=', "")
                        .trim()
                        .takeIf { it.isNotEmpty() }
                        ?.let(::add)
                }
            }
        }
    }.filter { it.isNotBlank() }
        .distinct()
        .sortedByDescending { it.length }

private val keyPattern = Regex("""(?i)\bKEY\s*=\s*[^\s"'<>]+""")

private val bearerPattern = Regex("""(?i)\bBearer\s+[^\s"'<>]+""")

private fun redactSecrets(
    value: String,
    secrets: List<String>,
): String {
    var result = value
    for (secret in secrets) {
        result = result.replace(secret, "[REDACTED]")
    }
    return result
        .replace(keyPattern, "KEY=[REDACTED]")
        .replace(bearerPattern, "Bearer [REDACTED]")
}
