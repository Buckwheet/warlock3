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
import warlockfe.warlock3.core.lichvm.LichVmChannelKind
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
 * One character's [WarlockSocket] on a Lich MicroVM agent WebSocket.
 *
 * A session runs one WebSocket for one or more characters: game data for character `i` uses
 * channel `2*i`, its log lines channel `2*i + 1`. Each [LichVmSocket] handles only its own
 * character's stream and input; closing it ends that character and the last active character's
 * close sends the session-wide `stop` handshake once and closes the WebSocket. The socket is
 * returned only after the agent acknowledges startup with `started`.
 */
@OptIn(ExperimentalAtomicApi::class)
class LichVmSocket internal constructor(
    private val owner: LichVmSessionSocket,
    val characterIndex: Int,
) : WarlockSocket {
    private val buffer = ByteArray(4096)

    override val isClosed: Boolean
        get() = owner.isCharacterLocallyClosed(characterIndex)

    override suspend fun connect(
        host: String,
        port: Int,
    ): Unit = throw UnsupportedOperationException("Connect a LichVmSocket with LichVmSocket.connect()")

    override suspend fun readLine(): String? = owner.readLine(characterIndex)

    override suspend fun readAvailable(min: Int): String? = owner.readAvailable(characterIndex, min, buffer)

    override fun ready(): Boolean = owner.ready(characterIndex)

    override suspend fun write(text: String) {
        writeBytes(text.encodeWindows1252())
    }

    internal suspend fun writeBytes(bytes: ByteArray) {
        owner.writeBytes(characterIndex, bytes)
    }

    override fun close() {
        owner.closeCharacter(characterIndex, cleanShutdown = true)
    }

    override fun closeWithoutSync() {
        owner.closeCharacter(characterIndex, cleanShutdown = false)
    }

    override suspend fun closeAndAwait() {
        close()
        owner.awaitCharacterClose(characterIndex)
    }

    override suspend fun closeWithoutSyncAndAwait() {
        closeWithoutSync()
        owner.awaitCharacterClose(characterIndex)
    }

    /** Waits for the bounded session `stop` handshake outcome. */
    suspend fun awaitStopped(): LichVmStopResult = owner.awaitStopped()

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
        ): LichVmSocket =
            connectCharacters(
                client = client,
                scope = scope,
                wsUrl = wsUrl,
                sessionToken = sessionToken,
                request = request,
                onLog = { _, line -> onLog(line) },
                onLogFile = onLogFile,
                onStopped = onStopped,
                stopAckTimeoutMillis = stopAckTimeoutMillis,
            ).single()

        /**
         * Connects one session for every character in [request] and returns one socket per
         * character, in request order. [onLog] receives each character's redacted log lines tagged
         * with its index.
         */
        suspend fun connectCharacters(
            client: HttpClient,
            scope: CoroutineScope,
            wsUrl: String,
            sessionToken: String,
            request: LichVmStartRequest,
            onLog: (characterIndex: Int, line: String) -> Unit = { _, _ -> },
            onLogFile: suspend (LichVmControl.LogFile) -> Unit = {},
            onStopped: suspend (LichVmStopResult) -> Unit = {},
            stopAckTimeoutMillis: Long = STOP_ACK_TIMEOUT_MS,
        ): List<LichVmSocket> {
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
            var created: LichVmSessionSocket? = null
            var handedOff = false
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

                        val socketSession =
                            LichVmSessionSocket(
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
                                characterCount = request.characters.size,
                            )
                        created = socketSession
                        socketSession.start(attemptScope)

                        logger.d {
                            "Sending Lich MicroVM start: " +
                                "characters=${request.characters.size}, " +
                                "scripts=${request.scriptsTarGzBase64 != null}, " +
                                "database=${request.lichDb3Base64 != null}"
                        }
                        session.send(
                            Frame.Text(
                                true,
                                LichVmProtocol.encodeStartBytes(request),
                            ),
                        )

                        socketSession.awaitStarted()
                        socketSession.sockets()
                    }
                // Ownership has transferred; cleanup below must not touch a live socket.
                created = null
                attemptJob = null
                handedOff = true
                return result
            } finally {
                if (!handedOff) {
                    withContext(NonCancellable) {
                        created?.let { socketSession ->
                            try {
                                socketSession.cleanup(cancelReader = true)
                            } catch (e: CancellationException) {
                                throw e
                            } catch (_: Exception) {
                            }
                        }
                        attemptJob?.cancel()
                        ownedClient.close()
                    }
                }
            }
        }
    }
}

/**
 * Shared WebSocket state for one Lich MicroVM session: frame reader, per-character game streams
 * and writers, the log-file queue and the session-wide `stop` handshake.
 */
@OptIn(ExperimentalAtomicApi::class)
internal class LichVmSessionSocket(
    private val session: WebSocketSession,
    private val ownedClient: HttpClient,
    private val attemptJob: Job,
    private val requestId: String,
    private val secrets: RedactionSecrets,
    private val onLog: (characterIndex: Int, line: String) -> Unit,
    private val onLogFile: suspend (LichVmControl.LogFile) -> Unit,
    private val onStopped: suspend (LichVmStopResult) -> Unit,
    private val stopAckTimeoutMillis: Long,
    characterCount: Int,
) {
    private class GameChunk(
        val payload: ByteArray,
        val accepted: CompletableDeferred<Unit>,
    )

    private class CharacterView(
        val index: Int,
    ) {
        val gameStream = ByteChannel(autoFlush = true)
        val locallyClosed = CompletableDeferred<Unit>()
        val closeCompletion = CompletableDeferred<Unit>()
        val gameFrames = Channel<GameChunk>(capacity = 1)
        val channelFinalized = AtomicBoolean(false)
        val retired = AtomicBoolean(false)
        val peerEnded = AtomicBoolean(false)

        @Volatile
        var gameWriter: Job? = null
    }

    private val characters = List(characterCount) { CharacterView(it) }
    private val remainingCharacters = AtomicReference(characterCount)
    private val started = CompletableDeferred<Unit>()
    private val stopOutcome = CompletableDeferred<LichVmStopResult>()
    private val stopPending = AtomicBoolean(false)
    private val stopResolved = AtomicBoolean(false)
    private val uncleanClose = AtomicBoolean(false)
    private val shutdownAuthorized = AtomicBoolean(false)
    private val stopDeliveryClaimed = AtomicBoolean(false)
    private val stopDeliveryDone = CompletableDeferred<Unit>()
    private val finalization = CompletableDeferred<Unit>()
    private val pendingStopPayload = AtomicReference<String?>(null)
    private val logFiles = Channel<LichVmControl.LogFile>(capacity = LOG_FILE_QUEUE_CAPACITY)
    private val writeMutex = Mutex()
    private val cleanupClaimed = AtomicBoolean(false)
    private val closeScope = CoroutineScope(SupervisorJob() + SharedDispatchers.compute)

    @Volatile
    private var reader: Job? = null

    @Volatile
    private var logWriter: Job? = null

    @Volatile
    private var startupSucceeded = false

    fun sockets(): List<LichVmSocket> = characters.map { LichVmSocket(this, it.index) }

    suspend fun awaitStarted() {
        started.await()
    }

    fun isCharacterLocallyClosed(index: Int): Boolean = characters[index].locallyClosed.isCompleted

    private fun character(index: Int): CharacterView =
        characters.getOrNull(index) ?: throw IOException("Unknown Lich MicroVM character channel")

    suspend fun readLine(index: Int): String? = character(index).gameStream.readWindows1252Line()

    suspend fun readAvailable(
        index: Int,
        min: Int,
        buffer: ByteArray,
    ): String? = character(index).gameStream.readWindows1252Available(buffer, min)

    fun ready(index: Int): Boolean = character(index).gameStream.availableForRead > 0

    suspend fun writeBytes(
        index: Int,
        bytes: ByteArray,
    ) {
        val view = character(index)
        writeMutex.withLock {
            if (view.locallyClosed.isCompleted) throw IOException("Socket is closed")
            val payload = stripCommandPrefix(bytes)
            try {
                session.send(
                    Frame.Binary(
                        fin = true,
                        data = LichVmProtocol.encodeGame(index, payload),
                    ),
                )
                session.flush()
            } catch (e: ClosedSendChannelException) {
                throw IOException("Socket is closed", e)
            }
        }
    }

    fun closeCharacter(
        index: Int,
        cleanShutdown: Boolean,
    ) {
        val view = character(index)
        if (!view.locallyClosed.complete(Unit)) {
            return
        }
        if (!cleanShutdown) {
            uncleanClose.store(true)
        }
        if (retire(view)) {
            startSessionClose()
        } else {
            closeScope.launch {
                closeCharacterOnly(view)
            }
        }
    }

    /** Marks [view] done once; true when it was the last character not yet retired. */
    private fun retire(view: CharacterView): Boolean {
        if (!view.retired.compareAndSet(false, true)) return false
        while (true) {
            val current = remainingCharacters.load()
            val next = current - 1
            if (remainingCharacters.compareAndSet(current, next)) return next == 0
        }
    }

    suspend fun awaitCharacterClose(index: Int) {
        character(index).closeCompletion.await()
    }

    suspend fun awaitStopped(): LichVmStopResult = stopOutcome.await()

    private fun startSessionClose() {
        shutdownAuthorized.store(!uncleanClose.load())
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
                                } catch (e: CancellationException) {
                                    throw e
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
                characters.forEach { it.closeCompletion.complete(Unit) }
                closeScope.cancel()
            }
        }
    }

    /** Ends one character's stream while other characters keep their session open. */
    private suspend fun closeCharacterOnly(view: CharacterView) {
        withContext(NonCancellable) {
            view.gameFrames.close()
            val writer = view.gameWriter
            if (writer != null) {
                writer.cancel()
                withTimeoutOrNull(CLOSE_TIMEOUT_MS) { writer.join() }
            }
            finalizeGameStream(view, null)
        }
        view.closeCompletion.complete(Unit)
    }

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
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                logger.d { "Lich MicroVM stop callback failed" }
            }
        } finally {
            stopDeliveryDone.complete(Unit)
        }
    }

    suspend fun cleanup(
        cancelReader: Boolean,
        fromReader: Boolean = false,
        failure: Throwable? = null,
        beforeLogDrain: suspend () -> Unit = {},
    ) {
        if (!cleanupClaimed.compareAndSet(false, true)) return
        withContext(NonCancellable) {
            try {
                val readerJob = reader
                val logWriterJob = logWriter
                if (cancelReader) {
                    readerJob?.cancel()
                    characters.forEach { it.gameWriter?.cancel() }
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
                val writersStopped = BooleanArray(characters.size)
                characters.forEachIndexed { i, view ->
                    val writerJob = view.gameWriter
                    writersStopped[i] =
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
                }
                characters.forEachIndexed { i, view ->
                    if (readerStopped && writersStopped[i]) {
                        // Both the reader and this game writer have stopped, so closing the stream
                        // cannot race a write into its buffer. A writer that never started left the
                        // channel untouched, so closing it is still safe.
                        finalizeGameStream(view, failure)
                    } else {
                        // A reader or writer may still be blocked in streaming callbacks. close() would
                        // flush the same buffer that write buffer mutates; cancel() only flips the
                        // channel's closed state.
                        abortGameStream(view)
                    }
                }
                try {
                    withTimeoutOrNull(CLOSE_TIMEOUT_MS) {
                        session.close()
                    }
                } catch (e: CancellationException) {
                    throw e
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

    private fun finalizeGameStream(
        view: CharacterView,
        failure: Throwable?,
    ) {
        if (!view.channelFinalized.compareAndSet(false, true)) return
        if (failure != null) {
            view.gameStream.cancel(failure)
        } else {
            view.gameStream.close()
        }
    }

    private fun abortGameStream(view: CharacterView) {
        if (!view.channelFinalized.compareAndSet(false, true)) return
        view.gameStream.cancel(LichVmException("Lich MicroVM socket closed"))
    }

    fun start(attemptScope: CoroutineScope) {
        reader =
            attemptScope
                .launch {
                    receiveFrames()
                }.also { readerJob ->
                    // invokeOnCompletion runs even when the scope is cancelled before the reader's
                    // body starts, so the startup waiter never stalls.
                    readerJob.invokeOnCompletion { cause ->
                        started.completeExceptionally(
                            if (cause is CancellationException) {
                                LichVmException("Lich MicroVM connection cancelled")
                            } else {
                                LichVmException("Lich MicroVM disconnected before startup")
                            },
                        )
                    }
                }
        characters.forEach { view ->
            view.gameWriter =
                attemptScope.launch {
                    writeGameFrames(view)
                }
        }
        logWriter =
            attemptScope.launch {
                writeLogFiles()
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
            val abnormal = stopResolved.compareAndSet(false, true)
            if (abnormal) {
                stopOutcome.complete(LichVmStopResult.Disconnected)
            }
            // No more game frames will be produced; writers drain what was queued first.
            characters.forEach { it.gameFrames.close() }
            logFiles.close()
            cleanup(cancelReader = false, fromReader = true, failure = failure) {
                if (abnormal && startupSucceeded) {
                    deliverStopOutcome(LichVmStopResult.Disconnected)
                }
            }
        }
    }

    private fun handlePeerExit(view: CharacterView) {
        if (!view.peerEnded.compareAndSet(false, true)) return
        retire(view)
        view.gameFrames.close()
        closeScope.launch {
            val writer = view.gameWriter
            if (writer != null) {
                val drained = withTimeoutOrNull(CLOSE_TIMEOUT_MS) { writer.join() } != null
                if (!drained) {
                    writer.cancel()
                    withTimeoutOrNull(CLOSE_TIMEOUT_MS) { writer.join() }
                }
            }
            finalizeGameStream(view, null)
            view.closeCompletion.complete(Unit)
        }
    }

    /**
     * Hands a game frame to the writer without parking the frame reader on stream backpressure.
     * The reader waits only until the bytes are copied into the stream's write buffer, so a later
     * close preserves them exactly like an in-flight write, while control frames such as `stopped`
     * remain reachable during shutdown.
     */
    private suspend fun enqueueGameFrame(
        view: CharacterView,
        payload: ByteArray,
    ) {
        if (view.locallyClosed.isCompleted || view.peerEnded.load()) return
        val chunk = GameChunk(payload, CompletableDeferred())
        val queued = view.gameFrames.trySend(chunk)
        if (queued.isSuccess) {
            // Sent directly into the buffered channel; wait for the writer to accept the payload.
        } else {
            if (queued.exceptionOrNull() is ClosedSendChannelException || view.locallyClosed.isCompleted) return
            var sent = false
            try {
                select<Unit> {
                    view.gameFrames.onSend(chunk) { sent = true }
                    view.locallyClosed.onAwait {}
                }
            } catch (_: ClosedSendChannelException) {
                sent = false
            }
            if (!sent) return
        }
        select<Unit> {
            chunk.accepted.onAwait {}
            view.locallyClosed.onAwait {}
        }
    }

    @OptIn(InternalAPI::class)
    private suspend fun writeGameFrames(view: CharacterView) {
        try {
            for (chunk in view.gameFrames) {
                view.gameStream.writeBuffer.write(chunk.payload, 0, chunk.payload.size)
                chunk.accepted.complete(Unit)
                view.gameStream.flush()
            }
        } catch (cause: CancellationException) {
            throw cause
        } catch (_: Exception) {
            // The game stream was closed or failed; no further payloads can be delivered.
        }
    }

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
                val index = control.character ?: return false
                val view = characters.getOrNull(index) ?: return true
                handlePeerExit(view)
                // Keep the session open while another character still has a live stream.
                return characters.any { !it.peerEnded.load() && !it.locallyClosed.isCompleted }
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

        val channel = message.channel
        val view = characters.getOrNull(channel.character) ?: return
        when (channel.kind) {
            LichVmChannelKind.GAME -> {
                if (!started.isCompleted) {
                    throw LichVmException(
                        "Game data received before agent startup",
                    )
                }

                enqueueGameFrame(view, message.payload)
            }

            LichVmChannelKind.LOG -> {
                val text = secrets.redact(message.payload.decodeToString())
                try {
                    onLog(view.index, text)
                } catch (e: Exception) {
                    // A diagnostic sink must not take the game connection down with it.
                    logger.d(e) { "Lich MicroVM log callback failed" }
                }
            }
        }
    }

    private companion object {
        val logger = Logger.withTag("LichVmSocketSession")

        const val CLOSE_TIMEOUT_MS = 2_000L
        const val LOG_FILE_QUEUE_CAPACITY = 32
        const val STOP_SEND_TIMEOUT_MS = 2_000L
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
