package warlockfe.warlock3.wrayth.network

import co.touchlab.kermit.Logger
import io.ktor.client.HttpClient
import io.ktor.client.plugins.logging.LogLevel
import io.ktor.client.plugins.logging.Logging
import io.ktor.client.plugins.websocket.DefaultClientWebSocketSession
import io.ktor.client.request.bearerAuth
import io.ktor.client.request.prepareRequest
import io.ktor.client.request.url
import io.ktor.http.URLBuilder
import io.ktor.http.URLProtocol
import io.ktor.http.Url
import io.ktor.http.takeFrom
import io.ktor.utils.io.ByteChannel
import io.ktor.utils.io.InternalAPI
import io.ktor.utils.io.availableForRead
import io.ktor.websocket.Frame
import io.ktor.websocket.WebSocketSession
import io.ktor.websocket.close
import io.ktor.websocket.readText
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.ClosedSendChannelException
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.selects.select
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
import warlockfe.warlock3.core.util.SharedDispatchers
import warlockfe.warlock3.core.util.encodeWindows1252
import kotlin.concurrent.Volatile
import kotlin.concurrent.atomics.AtomicBoolean
import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi

class LichVmException(
    message: String,
) : Exception(message)

/** Outcome of the `stop` handshake when a [LichVmSocket] closes. */
sealed interface LichVmStopResult {
    /**
     * The agent acknowledged `stop`; [lichDb3Base64] is its optional remote database payload.
     * [cleanShutdown] is true only when the close was an intentional clean shutdown that may
     * synchronize the remote database locally.
     */
    data class Stopped(
        val requestId: String?,
        val lichDb3Base64: String?,
        val cleanShutdown: Boolean = true,
    ) : LichVmStopResult {
        override fun toString(): String = "Stopped(requestId=$requestId, hasLichDb3=${lichDb3Base64 != null}, cleanShutdown=$cleanShutdown)"
    }

    /** The agent did not send `stopped` before the handshake deadline. */
    data object TimedOut : LichVmStopResult

    /** The connection ended abnormally before a `stopped` acknowledgement arrived. */
    data object Disconnected : LichVmStopResult
}

/**
 * A [WarlockSocket] for the Lich MicroVM agent's WebSocket protocol (v1).
 *
 * A single coroutine reads the WebSocket: text frames are agent control messages and binary
 * frames are channel-tagged game or log bytes. Game bytes are written to a continuous channel, so
 * frame boundaries are not message boundaries and Windows-1252 survives the trip untouched. Log
 * bytes go only to [onLog], never into the game stream.
 *
 * The socket is returned only after the agent acknowledges startup with `started`. A local
 * [close] marks the socket closed immediately, sends `stop` with the request id and waits (bounded)
 * for the agent's `stopped` acknowledgement before closing the WebSocket, so an optional remote
 * `lich.db3` payload can be captured; [LichVmStopResult] is delivered to `onStopped` and can also
 * be awaited with [awaitStopped]. A peer `exit` or close ends the game stream without reporting
 * the socket as locally closed, so the client notices EOF and disconnects normally. An agent
 * `error` after startup ends the game stream with that sanitized failure instead of a clean EOF.
 */
@OptIn(ExperimentalAtomicApi::class)
class LichVmSocket private constructor(
    private val session: WebSocketSession,
    private val ownedClient: HttpClient,
    private val attemptJob: Job,
    private val requestId: String,
    private val secrets: RedactionSecrets,
    private val onLog: (String) -> Unit,
    private val onLogFile: suspend (LichVmControl.LogFile) -> Unit,
    private val onStopped: suspend (LichVmStopResult) -> Unit,
    private val stopAckTimeoutMillis: Long,
) : WarlockSocket {
    private val gameStream = ByteChannel(autoFlush = true)
    private val buffer = ByteArray(4096)
    private val started = CompletableDeferred<Unit>()
    private val locallyClosed = CompletableDeferred<Unit>()
    private val stopOutcome = CompletableDeferred<LichVmStopResult>()
    private val closeCompletion = CompletableDeferred<Unit>()
    private val stopPending = AtomicBoolean(false)
    private val stopResolved = AtomicBoolean(false)
    private val shutdownAuthorized = AtomicBoolean(false)
    private val stopDeliveryClaimed = AtomicBoolean(false)
    private val stopDeliveryDone = CompletableDeferred<Unit>()
    private val finalization = CompletableDeferred<Unit>()
    private val pendingStopPayload = AtomicReference<String?>(null)
    private val gameFrames = Channel<GameChunk>(capacity = 1)
    private val logFiles = Channel<LichVmControl.LogFile>(capacity = LOG_FILE_QUEUE_CAPACITY)
    private val writeMutex = Mutex()
    private val cleanupClaimed = AtomicBoolean(false)
    private val channelFinalized = AtomicBoolean(false)
    private val closeScope = CoroutineScope(SupervisorJob() + SharedDispatchers.compute)

    @Volatile
    private var reader: Job? = null

    @Volatile
    private var gameWriter: Job? = null

    @Volatile
    private var logWriter: Job? = null

    @Volatile
    private var startupSucceeded = false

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
        startClose(cleanShutdown = true)
    }

    override fun closeWithoutSync() {
        startClose(cleanShutdown = false)
    }

    private fun startClose(cleanShutdown: Boolean) {
        if (!locallyClosed.complete(Unit)) {
            return
        }
        shutdownAuthorized.store(cleanShutdown)
        closeScope.launch {
            try {
                withContext(NonCancellable) {
                    val outcome =
                        if (stopOutcome.isCompleted) {
                            // The reader already reported an abnormal end; there is nothing to stop.
                            stopOutcome.await()
                        } else {
                            val sent =
                                try {
                                    withTimeoutOrNull(STOP_SEND_TIMEOUT_MS) {
                                        writeMutex.withLock {
                                            // Only a stop this socket requested may authorize a
                                            // database sync, so mark it pending as it is sent.
                                            stopPending.store(true)
                                            try {
                                                session.send(Frame.Text(LichVmProtocol.encodeStop(requestId)))
                                                session.flush()
                                            } catch (cause: Throwable) {
                                                stopPending.store(false)
                                                throw cause
                                            }
                                        }
                                    } != null
                                } catch (_: Exception) {
                                    // The agent may already have disconnected.
                                    false
                                }
                            if (!sent) {
                                if (stopResolved.compareAndSet(false, true)) {
                                    stopOutcome.complete(LichVmStopResult.Disconnected)
                                }
                                stopOutcome.await()
                            } else {
                                withTimeoutOrNull(stopAckTimeoutMillis) {
                                    stopOutcome.await()
                                } ?: run {
                                    if (stopResolved.compareAndSet(false, true)) {
                                        stopOutcome.complete(LichVmStopResult.TimedOut)
                                    }
                                    stopOutcome.await()
                                }
                            }
                        }
                    cleanup(cancelReader = true) {
                        deliverStopOutcome(outcome)
                    }
                    finalization.await()
                    // If the reader owned cleanup, its callback may not have been delivered yet.
                    deliverStopOutcome(outcome)
                }
            } finally {
                closeCompletion.complete(Unit)
                closeScope.cancel()
            }
        }
    }

    override suspend fun closeAndAwait() {
        close()
        closeCompletion.await()
    }

    override suspend fun closeWithoutSyncAndAwait() {
        closeWithoutSync()
        closeCompletion.await()
    }

    /** Waits for the bounded `stop` handshake outcome. */
    suspend fun awaitStopped(): LichVmStopResult = stopOutcome.await()

    private suspend fun deliverStopOutcome(outcome: LichVmStopResult) {
        if (!stopDeliveryClaimed.compareAndSet(false, true)) {
            stopDeliveryDone.await()
            return
        }
        try {
            val payload = pendingStopPayload.exchange(null)
            val delivered =
                if (outcome is LichVmStopResult.Stopped) {
                    outcome.copy(lichDb3Base64 = payload)
                } else {
                    outcome
                }
            try {
                onStopped(delivered)
            } catch (_: Exception) {
                logger.d { "Lich MicroVM stop callback failed" }
            }
        } finally {
            stopDeliveryDone.complete(Unit)
        }
    }

    private suspend fun cleanup(
        cancelReader: Boolean,
        fromReader: Boolean = false,
        failure: Throwable? = null,
        beforeLogDrain: suspend () -> Unit = {},
    ) {
        if (!cleanupClaimed.compareAndSet(false, true)) return
        withContext(NonCancellable) {
            try {
                val readerJob = reader
                val writerJob = gameWriter
                val logWriterJob = logWriter
                if (cancelReader) {
                    readerJob?.cancel()
                    writerJob?.cancel()
                }
                val readerStopped =
                    when {
                        fromReader || readerJob == null -> {
                            true
                        }

                        else -> {
                            withTimeoutOrNull(CLOSE_TIMEOUT_MS) { readerJob.join() } != null
                        }
                    }
                val writerStopped =
                    when {
                        writerJob == null -> {
                            true
                        }

                        cancelReader -> {
                            withTimeoutOrNull(CLOSE_TIMEOUT_MS) { writerJob.join() } != null
                        }

                        else -> {
                            // A peer exit lets already-queued game bytes drain if anyone is reading.
                            withTimeoutOrNull(CLOSE_TIMEOUT_MS) { writerJob.join() } != null ||
                                run {
                                    writerJob.cancel()
                                    withTimeoutOrNull(CLOSE_TIMEOUT_MS) { writerJob.join() } != null
                                }
                        }
                    }
                if (readerStopped && writerStopped) {
                    // Both the reader and the game writer have stopped, so closing the stream
                    // cannot race a write into its buffer. A reader that never entered its body
                    // left the channel untouched, so closing it is still safe.
                    finalizeGameStream(failure)
                } else {
                    // A reader or writer may still be blocked in streaming callbacks. close() would
                    // flush the same buffer that write buffer mutates; cancel() only flips the
                    // channel's closed state.
                    abortGameStream()
                }
                try {
                    withTimeoutOrNull(CLOSE_TIMEOUT_MS) {
                        session.close()
                    }
                } catch (_: Exception) {
                    // The connection may already be unavailable.
                }
                // Report the stop outcome before waiting on queued log writes, so a slow disk
                // cannot delay the stop callback. Accepted chunks still drain before completion.
                beforeLogDrain()
                logFiles.close()
                if (logWriterJob != null) {
                    // A stalled disk write must not hold the connection open indefinitely; the
                    // stop acknowledgement and game stream teardown never wait on log file I/O.
                    // Accepted chunks get a bounded drain before the writer is cancelled.
                    val drained = withTimeoutOrNull(CLOSE_TIMEOUT_MS) { logWriterJob.join() } != null
                    if (!drained) {
                        logWriterJob.cancel()
                        withTimeoutOrNull(CLOSE_TIMEOUT_MS) { logWriterJob.join() }
                    }
                }
                session.coroutineContext[Job]?.cancel()
                attemptJob.cancel()
            } finally {
                ownedClient.close()
                finalization.complete(Unit)
            }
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

    private fun abortGameStream() {
        if (!channelFinalized.compareAndSet(false, true)) return
        gameStream.cancel(LichVmException("Lich MicroVM socket closed"))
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
            val abnormal = stopResolved.compareAndSet(false, true)
            if (abnormal) {
                stopOutcome.complete(LichVmStopResult.Disconnected)
            }
            // No more game frames will be produced; the writer drains what was queued first.
            gameFrames.close()
            logFiles.close()
            cleanup(cancelReader = false, fromReader = true, failure = failure) {
                if (abnormal && startupSucceeded) {
                    deliverStopOutcome(LichVmStopResult.Disconnected)
                }
            }
        }
    }

    /**
     * Hands a game frame to the writer without parking the frame reader on stream backpressure.
     * The reader waits only until the bytes are copied into the stream's write buffer, so a later
     * close preserves them exactly like an in-flight write, while control frames such as `stopped`
     * remain reachable during shutdown.
     */
    private suspend fun enqueueGameFrame(payload: ByteArray) {
        if (locallyClosed.isCompleted) return
        val chunk = GameChunk(payload, CompletableDeferred())
        val queued = gameFrames.trySend(chunk)
        if (queued.isSuccess) {
            // Sent directly into the buffered channel; wait for the writer to accept the payload.
        } else {
            if (queued.exceptionOrNull() is ClosedSendChannelException || locallyClosed.isCompleted) return
            var sent = false
            try {
                select<Unit> {
                    gameFrames.onSend(chunk) { sent = true }
                    locallyClosed.onAwait {}
                }
            } catch (_: ClosedSendChannelException) {
                sent = false
            }
            if (!sent) return
        }
        select<Unit> {
            chunk.accepted.onAwait {}
            locallyClosed.onAwait {}
        }
    }

    @OptIn(InternalAPI::class)
    private suspend fun writeGameFrames() {
        try {
            for (chunk in gameFrames) {
                gameStream.writeBuffer.write(chunk.payload, 0, chunk.payload.size)
                chunk.accepted.complete(Unit)
                gameStream.flush()
            }
        } catch (cause: CancellationException) {
            throw cause
        } catch (_: Exception) {
            // The game stream was closed or failed; no further payloads can be delivered.
        }
    }

    private class GameChunk(
        val payload: ByteArray,
        val accepted: CompletableDeferred<Unit>,
    )

    private suspend fun writeLogFiles() {
        for (logFile in logFiles) {
            try {
                onLogFile(logFile)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                // A local log-file failure must not take the game connection down with it.
                logger.w(e) { "Lich MicroVM log file callback failed" }
            }
        }
    }

    private suspend fun handleControl(text: String): Boolean {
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

                startupSucceeded = true
                started.complete(Unit)
            }

            is LichVmControl.Error -> {
                throw LichVmException(
                    secrets.redact(control.message),
                )
            }

            is LichVmControl.Exit -> {
                return false
            }

            is LichVmControl.Stopped -> {
                if (control.requestId != null && control.requestId != requestId) {
                    return true
                }
                // A `stopped` frame may only authorize a local overwrite while our own stop is
                // pending; an unsolicited one must not complete the outcome.
                if (!stopPending.load() || !stopResolved.compareAndSet(false, true)) {
                    return true
                }
                val cleanShutdown = shutdownAuthorized.load()
                // Deliver the Base64 payload once via onStopped; keep only the payload-free summary
                // on stopOutcome so disconnected tabs do not retain megabytes of database text.
                pendingStopPayload.store(if (cleanShutdown) control.lichDb3Base64 else null)
                stopOutcome.complete(
                    LichVmStopResult.Stopped(
                        requestId = control.requestId,
                        lichDb3Base64 = null,
                        cleanShutdown = cleanShutdown,
                    ),
                )
            }

            is LichVmControl.LogFile -> {
                // Never wait for disk I/O on the WebSocket reader: a stalled write would block
                // later game frames and the `stopped` acknowledgement. A bounded queue keeps
                // chunk order while shedding chunks instead of blocking the connection. Chunks
                // remain accepted while a local close waits for `stopped`, since the agent may
                // send its final log chunks before acknowledging the stop.
                val queued = logFiles.trySend(control)
                if (queued.isFailure && !queued.isClosed) {
                    logger.w { "Lich MicroVM log file queue is full; dropping a chunk" }
                }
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

                enqueueGameFrame(message.payload)
            }

            LichVmChannel.LOG -> {
                val text = secrets.redact(message.payload.decodeToString())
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
        private const val LOG_FILE_QUEUE_CAPACITY = 32
        private const val STOP_SEND_TIMEOUT_MS = 2_000L
        private const val STOP_ACK_TIMEOUT_MS = 10_000L

        suspend fun connect(
            client: HttpClient,
            scope: CoroutineScope,
            wsUrl: String,
            sessionToken: String,
            request: LichVmStartRequest,
            onLog: (String) -> Unit = {},
            onLogFile: suspend (LichVmControl.LogFile) -> Unit = {},
            onStopped: suspend (LichVmStopResult) -> Unit = {},
            stopAckTimeoutMillis: Long = STOP_ACK_TIMEOUT_MS,
        ): LichVmSocket {
            val validatedUrl = validateWebSocketUrl(wsUrl)
            // Redirects are off for this connection: the bearer token and SAL start frame must
            // only ever reach the endpoint the caller (or its trusted orchestrator) addressed.
            // The derived client also disables HTTP logging because the upgrade carries the
            // bearer token and the start frame carries the SAL key.
            val ownedClient =
                client.config {
                    followRedirects = false
                    installOrReplace(Logging) {
                        level = LogLevel.NONE
                    }
                }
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
                                    ownedClient.prepareRequest {
                                        url {
                                            takeFrom(validatedUrl)
                                        }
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
                                ownedClient = ownedClient,
                                attemptJob = job,
                                requestId = request.requestId,
                                secrets =
                                    RedactionSecrets(
                                        buildSecrets(sessionToken, request),
                                        request.scriptsTarGzBase64,
                                        request.lichDb3Base64,
                                    ),
                                onLog = onLog,
                                onLogFile = onLogFile,
                                onStopped = onStopped,
                                stopAckTimeoutMillis = stopAckTimeoutMillis,
                            )
                        socket = created
                        created.reader =
                            attemptScope
                                .launch {
                                    created.receiveFrames()
                                }.also { reader ->
                                    // invokeOnCompletion runs even when the scope is cancelled before
                                    // the reader's body starts, so the startup waiter never stalls.
                                    reader.invokeOnCompletion { cause ->
                                        created.started.completeExceptionally(
                                            if (cause is CancellationException) {
                                                LichVmException("Lich MicroVM connection cancelled")
                                            } else {
                                                LichVmException("Lich MicroVM disconnected before startup")
                                            },
                                        )
                                    }
                                }
                        created.gameWriter =
                            attemptScope.launch {
                                created.writeGameFrames()
                            }
                        created.logWriter =
                            attemptScope.launch {
                                created.writeLogFiles()
                            }

                        logger.d {
                            "Sending Lich MicroVM start: " +
                                "scripts=${request.scriptsTarGzBase64 != null}, " +
                                "database=${request.lichDb3Base64 != null}"
                        }
                        session.send(
                            Frame.Text(
                                true,
                                LichVmProtocol.encodeStartBytes(request),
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
                    ownedClient.close()
                }
                throw exception
            }
        }
    }
}

private fun validateWebSocketUrl(wsUrl: String): Url {
    val trimmed = wsUrl.trim()
    val schemeEnd = trimmed.indexOf("://")
    if (schemeEnd <= 0) {
        throw IllegalArgumentException("Lich MicroVM WebSocket URL must use ws or wss")
    }
    val authorityStart = schemeEnd + 3
    val authorityEnd =
        trimmed.indexOfAny(charArrayOf('/', '?', '#'), authorityStart).let {
            if (it == -1) trimmed.length else it
        }
    // Check the authority itself before Ktor's URL parser fills in its default origin host or
    // consumes extra leading slashes as part of a host.
    if (authorityStart >= trimmed.length || authorityEnd <= authorityStart) {
        throw IllegalArgumentException("Lich MicroVM WebSocket URL must include a host")
    }
    // Parse into an explicit builder and check the host before build()/Url() fill in Ktor's
    // default origin host, which would otherwise turn a hostless URL into localhost.
    val builder = URLBuilder()
    try {
        builder.takeFrom(trimmed)
    } catch (cause: Exception) {
        throw IllegalArgumentException("Invalid Lich MicroVM WebSocket URL", cause)
    }
    if (builder.protocolOrNull != URLProtocol.WS && builder.protocolOrNull != URLProtocol.WSS) {
        throw IllegalArgumentException("Lich MicroVM WebSocket URL must use ws or wss")
    }
    if (builder.host.isBlank()) {
        throw IllegalArgumentException("Lich MicroVM WebSocket URL must include a host")
    }
    if (!builder.user.isNullOrEmpty() || !builder.password.isNullOrEmpty()) {
        throw IllegalArgumentException("Lich MicroVM WebSocket URL must not embed credentials")
    }
    return builder.build()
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

internal class RedactionSecrets(
    secrets: List<String>,
    scripts: String?,
    database: String?,
) {
    private val secrets: List<String> = secrets

    // Match long Base64 runs instead of retaining upload payloads on the live socket.
    private val uploadPattern: Regex? =
        listOfNotNull(scripts, database)
            .filter { it.isNotBlank() }
            .minOfOrNull { it.length }
            ?.let { Regex("[A-Za-z0-9+/=_-]{${it.coerceAtLeast(4)},}") }

    fun redact(value: String): String {
        val result = redactSecrets(value, secrets)
        return uploadPattern?.let { result.replace(it, "[REDACTED]") } ?: result
    }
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
