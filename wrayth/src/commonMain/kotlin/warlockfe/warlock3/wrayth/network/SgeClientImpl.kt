package warlockfe.warlock3.wrayth.network

import co.touchlab.kermit.Logger
import io.ktor.network.selector.SelectorManager
import io.ktor.utils.io.ByteReadChannel
import io.ktor.utils.io.ByteWriteChannel
import io.ktor.utils.io.ClosedWriteChannelException
import io.ktor.utils.io.core.toByteArray
import io.ktor.utils.io.readAvailable
import io.ktor.utils.io.writeByteArray
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.mapNotNull
import kotlinx.coroutines.flow.onSubscription
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.io.IOException
import warlockfe.warlock3.core.network.SocketConnection
import warlockfe.warlock3.core.network.openPlainSocket
import warlockfe.warlock3.core.network.openTLSSocket
import warlockfe.warlock3.core.sge.AutoConnectResult
import warlockfe.warlock3.core.sge.SgeCharacter
import warlockfe.warlock3.core.sge.SgeClient
import warlockfe.warlock3.core.sge.SgeError
import warlockfe.warlock3.core.sge.SgeEvent
import warlockfe.warlock3.core.sge.SgeGame
import warlockfe.warlock3.core.sge.SgeSettings
import warlockfe.warlock3.core.sge.SimuGameCredentials
import warlockfe.warlock3.core.sge.StoredConnection
import warlockfe.warlock3.core.util.decodeWindows1252
import warlockfe.warlock3.core.util.encodeWindows1252
import kotlin.math.min
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

// How long the server has to be silent before what it has sent so far counts as a whole response.
private val RESPONSE_GAP = 100.milliseconds

class SgeClientImpl(
    private val ioDispatcher: CoroutineDispatcher,
    selectorManager: SelectorManager? = null,
) : SgeClient {
    private val logger = Logger.withTag("SgeClient")

    // A selector is a thread plus native FDs, not something to make per login: only a client that
    // had to create its own closes it.
    private val ownsSelectorManager = selectorManager == null
    val selectorManager: SelectorManager = selectorManager ?: SelectorManager(ioDispatcher)
    internal var connectionFactoryForTest: (suspend (SgeSettings) -> SocketConnection)? = null
    private var closeConnection: (() -> Unit)? = null
    private lateinit var receiveChannel: ByteReadChannel
    private lateinit var sendChannel: ByteWriteChannel
    private val _eventFlow = MutableSharedFlow<SgeEvent>()
    override val eventFlow = _eventFlow.asSharedFlow()
    private val buffer = ByteArray(8192)
    private var bufferPosition = 0
    private var bufferLength = 0
    private val lineBuffer = StringBuilder()
    private val passwordHash: ByteArray = ByteArray(32)
    private var terminated = false
    private var username: String? = null
    private var secure: Boolean = true

    private val tlsExceptionHandler =
        CoroutineExceptionHandler { _, throwable ->
            if (throwable is ClosedWriteChannelException) {
                logger.d { "TLS channel closed during handshake: ${throwable.message}" }
            } else {
                logger.e(throwable) { "Unexpected TLS error" }
            }
            if (!_eventFlow.tryEmit(SgeEvent.SgeErrorEvent(SgeError.UNKNOWN_ERROR))) {
                logger.e { "Failed to emit SgeErrorEvent" }
            }
        }
    private val scope = CoroutineScope(ioDispatcher + SupervisorJob() + tlsExceptionHandler)

    override suspend fun connect(settings: SgeSettings): Boolean {
        secure = settings.secure
        return withContext(ioDispatcher) {
            try {
                logger.d { "connecting..." }
                val conn =
                    connectionFactoryForTest?.invoke(settings) ?: if (secure) {
                        openTLSSocket(
                            selectorManager = selectorManager,
                            host = settings.host,
                            port = settings.port,
                            certificate = settings.certificate,
                            coroutineContext = scope.coroutineContext,
                        )
                    } else {
                        openPlainSocket(
                            selectorManager = selectorManager,
                            host = settings.host,
                            port = settings.port,
                            coroutineContext = scope.coroutineContext,
                        )
                    }
                receiveChannel = conn.readChannel
                sendChannel = conn.writeChannel
                closeConnection = conn.close

                // request password hash
                bufferPosition = 0
                bufferLength = 0
                lineBuffer.clear()
                terminated = false
                send("K\n")

                if (!readPasswordHash()) {
                    logger.e { "Error reading password hash" }
                    closeActiveConnection()
                    return@withContext false
                }

                scope.launch {
                    try {
                        while (true) {
                            val line = readResponse()
                            if (line != null) {
                                handleData(line)
                            } else {
                                break
                            }
                        }
                    } catch (_: IOException) {
                        logger.d { "SGE read failed" }
                        _eventFlow.emit(SgeEvent.SgeErrorEvent(SgeError.UNKNOWN_ERROR))
                    } finally {
                        logger.d { "Closing connection" }
                        closeConnection?.invoke()
                    }
                }
                true
            } catch (_: Exception) {
                logger.d { "SGE connection failed" }
                closeActiveConnection()
                false
            }
        }
    }

    private suspend fun handleData(line: String) {
        logger.d { "Received SGE response" }

        when (val response = parseServerResponse(line)) {
            is SgeResponse.SgeErrorResponse -> {
                _eventFlow.emit(SgeEvent.SgeErrorEvent(response.error))
            }

            SgeResponse.SgeLoginSucceededResponse -> {
                _eventFlow.emit(SgeEvent.SgeLoginSucceededEvent)
            }

            is SgeResponse.SgeGameListResponse -> {
                _eventFlow.emit(
                    SgeEvent.SgeGamesReadyEvent(
                        response.games,
                    ),
                )
            }

            SgeResponse.SgeGameDetailsResponse -> {
                _eventFlow.emit(SgeEvent.SgeGameSelectedEvent)
            }

            is SgeResponse.SgeCharacterListResponse -> {
                _eventFlow.emit(
                    SgeEvent.SgeCharactersReadyEvent(
                        response.characters,
                    ),
                )
            }

            is SgeResponse.SgeReadyToPlayResponse -> {
                logger.d { "Received SGE launch response" }
                closeActiveConnection()
                val credentials = SimuGameCredentials.fromSgeProperties(response.properties)
                if (credentials == null) {
                    logger.d { "Invalid SGE launch properties" }
                    _eventFlow.emit(SgeEvent.SgeErrorEvent(SgeError.UNKNOWN_ERROR))
                } else {
                    logger.d { "SGE launch credentials validated" }
                    _eventFlow.emit(SgeEvent.SgeReadyToPlayEvent(credentials))
                }
            }

            SgeResponse.SgeInvalidLaunchResponse -> {
                logger.d { "Invalid SGE launch properties" }
                closeActiveConnection()
                _eventFlow.emit(SgeEvent.SgeErrorEvent(SgeError.UNKNOWN_ERROR))
            }

            SgeResponse.SgeUnrecognizedResponse -> {
                // Don't leave the login flow waiting on data we can't interpret; report it.
                logger.w { "Unrecognized SGE response, treating as error" }
                _eventFlow.emit(SgeEvent.SgeErrorEvent(SgeError.UNKNOWN_ERROR))
            }
        }
    }

    private fun closeActiveConnection() {
        closeConnection?.invoke()
        closeConnection = null
    }

    private fun parseServerResponse(line: String): SgeResponse =
        when (line.firstOrNull()) {
            'A' -> parseLoginResponse(line)

            'M' -> parseGameList(line)

            // We're ignoring the details. Some might be interesting if your account is deactivated
            'G' -> SgeResponse.SgeGameDetailsResponse

            'C' -> parseCharacterList(line)

            'L' -> parseReadyToPlay(line)

            // The server replies with a bare "?" when it cannot parse the command we sent
            // (e.g. a malformed login). Surface it as an error instead of waiting for a timeout.
            '?' -> SgeResponse.SgeErrorResponse(SgeError.UNKNOWN_ERROR)

            else -> SgeResponse.SgeUnrecognizedResponse
        }

    private fun parseLoginResponse(line: String): SgeResponse {
        val tokens = line.split('\t')
        return when {
            tokens.size < 3 -> SgeResponse.SgeErrorResponse(SgeError.UNKNOWN_ERROR)
            tokens[2] == "PASSWORD" -> SgeResponse.SgeErrorResponse(SgeError.INVALID_PASSWORD)
            tokens[2] == "REJECT" -> SgeResponse.SgeErrorResponse(SgeError.ACCOUNT_REJECTED)
            tokens[2] == "NORECORD" -> SgeResponse.SgeErrorResponse(SgeError.INVALID_ACCOUNT)
            tokens[1].equals(username, true) -> SgeResponse.SgeLoginSucceededResponse
            else -> SgeResponse.SgeErrorResponse(SgeError.UNKNOWN_ERROR)
        }
    }

    private fun parseGameList(line: String): SgeResponse {
        val games = ArrayList<SgeGame>()
        // tab delineated list of games, dropping the M
        val tokens = line.split("\t").drop(1)
        for (i in 1 until tokens.size step 2) {
            val gameCode = tokens[i - 1]
            val gameName = tokens[i]
            games.add(SgeGame(gameName, gameCode, null))
        }
        return SgeResponse.SgeGameListResponse(games)
    }

    private fun parseCharacterList(line: String): SgeResponse {
        val characters = ArrayList<SgeCharacter>()
        val tokens = line.split("\t").drop(5)
        for (i in 1 until tokens.size step 2) {
            characters.add(SgeCharacter(tokens[i], tokens[i - 1]))
        }
        return SgeResponse.SgeCharacterListResponse(characters)
    }

    private fun parseReadyToPlay(line: String): SgeResponse {
        // status\tproperties
        val tokens = line.split("\t")
        return when (tokens.getOrNull(1)) {
            "OK" -> {
                val properties = mutableMapOf<String, String>()
                for (element in tokens.drop(2)) {
                    val separator = element.indexOf('=')
                    if (separator <= 0) {
                        return SgeResponse.SgeInvalidLaunchResponse
                    }
                    properties[element.substring(0, separator)] = element.substring(separator + 1)
                }
                SgeResponse.SgeReadyToPlayResponse(properties)
            }

            "PROBLEM" -> {
                SgeResponse.SgeErrorResponse(SgeError.ACCOUNT_EXPIRED)
            }

            else -> {
                SgeResponse.SgeErrorResponse(SgeError.UNKNOWN_ERROR)
            }
        }
    }

    // The K response is a fixed-length password hash followed either by an LF/CRLF terminator
    // (handled by consuming it before reading responses) or by silence (the upstream idle-gap
    // protocol). Consume any terminator now so it cannot surface as an extra or prefixed reply.
    private suspend fun readPasswordHash(): Boolean {
        for (index in passwordHash.indices) {
            val next = nextByte()
            if (next < 0) return false
            passwordHash[index] = next.toByte()
        }
        if (bufferPosition >= bufferLength) {
            val more = withTimeoutOrNull(RESPONSE_GAP) { receiveChannel.awaitContent() }
            if (more != true) {
                terminated = false
                return true
            }
        }
        terminated = true
        return when (nextByte()) {
            '\n'.code -> true
            '\r'.code -> nextByte() == '\n'.code
            else -> false
        }
    }

    private suspend fun nextByte(): Int {
        if (bufferPosition >= bufferLength) {
            val len = receiveChannel.readAvailable(buffer)
            if (len <= 0) {
                bufferPosition = 0
                bufferLength = 0
                return -1
            }
            bufferPosition = 0
            bufferLength = len
        }
        return buffer[bufferPosition++].toInt() and 0xFF
    }

    private suspend fun readline(): String? {
        while (true) {
            val newlineIndex = lineBuffer.indexOf('\n')
            if (newlineIndex >= 0) {
                // Only the LF is a line terminator; a CR before it is part of the line content.
                val line = lineBuffer.substring(0, newlineIndex)
                lineBuffer.deleteRange(0, newlineIndex + 1)
                return line
            }
            if (bufferPosition < bufferLength) {
                lineBuffer.append(buffer.decodeWindows1252(bufferPosition, bufferLength - bufferPosition))
                bufferPosition = bufferLength
                continue
            }
            val len = receiveChannel.readAvailable(buffer)
            if (len <= 0) {
                if (lineBuffer.isEmpty()) {
                    return null
                }
                // An unterminated line at EOF is a truncated response, not a complete message.
                throw IOException("SGE connection closed with an incomplete response")
            }
            bufferPosition = 0
            bufferLength = len
        }
    }

    private suspend fun readResponse(): String? {
        if (terminated) return readline()
        val response = StringBuilder()
        while (true) {
            val length = receiveChannel.readAvailable(buffer)
            if (length <= 0) {
                if (response.isEmpty()) return null
                throw IOException("SGE connection closed with an incomplete response")
            }
            response.append(buffer.decodeWindows1252(0, length))
            // Only the wait is timed, not the read, so a timeout cannot drop data already taken.
            val more = withTimeoutOrNull(RESPONSE_GAP) { receiveChannel.awaitContent() } ?: return response.toString()
            if (!more) throw IOException("SGE connection closed with an incomplete response")
        }
    }

    private suspend fun send(string: String) {
        withContext(ioDispatcher) {
            logger.d { "Sending SGE request" }
            sendChannel.writeByteArray(string.encodeWindows1252())
        }
    }

    private suspend fun send(bytes: ByteArray) {
        withContext(ioDispatcher) {
            logger.d { "Sending SGE login request" }
            sendChannel.writeByteArray(bytes)
        }
    }

    override suspend fun login(
        username: String,
        password: String,
    ) {
        this@SgeClientImpl.username = username
        if (password.isEmpty()) {
            // An empty password produces a malformed "A\t<user>\t\n" command that the server
            // rejects with "?". Fail up front with a clear error instead of sending it.
            logger.w { "Refusing to log in with an empty password" }
            _eventFlow.emit(SgeEvent.SgeErrorEvent(SgeError.INVALID_PASSWORD))
            return
        }
        val encryptedPassword = encryptPassword(password.encodeWindows1252())
        val output = "A\t$username\t".encodeWindows1252() + encryptedPassword + '\n'.code.toByte()
        send(output)
    }

    private fun encryptPassword(password: ByteArray): ByteArray {
        val length = min(password.size, passwordHash.size)
        return ByteArray(length) { n ->
            ((passwordHash[n].toInt() xor (password[n].toInt() - 32)) + 32).toByte()
        }
    }

    override suspend fun requestGameList() {
        // request game list
        send("M\n")
    }

    override suspend fun requestCharacterList() {
        send("C\n")
    }

    override suspend fun selectGame(gameCode: String) {
        send("G\t${gameCode}\n")
    }

    override suspend fun selectCharacter(characterCode: String) {
        send("L\t${characterCode}\tSTORM\n")
    }

    override fun close() {
        closeConnection?.invoke()
        closeConnection = null
        scope.cancel()
        if (ownsSelectorManager) selectorManager.close()
    }

    override suspend fun autoConnect(
        settings: SgeSettings,
        connection: StoredConnection,
    ): AutoConnectResult {
        val password = connection.password
        if (password.isNullOrEmpty()) {
            logger.e { "No password stored for ${connection.username}; cannot auto-connect" }
            return AutoConnectResult.Failure("No password saved for ${connection.username}")
        }
        if (!connect(settings)) {
            logger.e { "Unable to connect to server" }
            return AutoConnectResult.Failure("Could not connect to SGE")
        }

        // Drive the login as one continuous collection rather than re-subscribing per step. eventFlow
        // has no replay or buffer, so a response that arrived in the gap between two eventFlow.first()
        // subscriptions was dropped, and the next step then waited out the whole timeout. A single
        // uninterrupted collector always has a subscriber present (the read loop's emits rendezvous
        // with it instead of being dropped), and sending the login from onSubscription guarantees we
        // are subscribed before the first response can come back. Each step returns null to keep
        // collecting; the first non-null result completes the flow.
        return withTimeoutOrNull(30.seconds) {
            eventFlow
                .onSubscription {
                    login(username = connection.username, password = password)
                }.mapNotNull { event ->
                    when (event) {
                        is SgeEvent.SgeLoginSucceededEvent -> {
                            selectGame(connection.code)
                            null
                        }

                        is SgeEvent.SgeGameSelectedEvent -> {
                            requestCharacterList()
                            null
                        }

                        is SgeEvent.SgeCharactersReadyEvent -> {
                            val sgeCharacter =
                                event.characters.firstOrNull { it.name.equals(connection.character, true) }
                            if (sgeCharacter == null) {
                                AutoConnectResult.Failure("Could not find character: ${connection.character}")
                            } else {
                                selectCharacter(sgeCharacter.code)
                                null
                            }
                        }

                        is SgeEvent.SgeReadyToPlayEvent -> {
                            AutoConnectResult.Success(event.credentials)
                        }

                        is SgeEvent.SgeErrorEvent -> {
                            AutoConnectResult.Failure("Error code (${event.errorCode})")
                        }

                        else -> {
                            logger.i { "Unrecognized event: $event" }
                            null
                        }
                    }
                }.first()
        } ?: AutoConnectResult.Failure("Timed out waiting for SGE response")
    }
}

sealed class SgeResponse {
    data object SgeLoginSucceededResponse : SgeResponse()

    data class SgeGameListResponse(
        val games: List<SgeGame>,
    ) : SgeResponse()

    data object SgeGameDetailsResponse : SgeResponse()

    data class SgeCharacterListResponse(
        val characters: List<SgeCharacter>,
    ) : SgeResponse()

    data class SgeReadyToPlayResponse(
        val properties: Map<String, String>,
    ) : SgeResponse()

    data object SgeUnrecognizedResponse : SgeResponse()

    data object SgeInvalidLaunchResponse : SgeResponse()

    data class SgeErrorResponse(
        val error: SgeError,
    ) : SgeResponse()
}
