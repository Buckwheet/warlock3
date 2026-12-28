package warlockfe.warlock3.compose

import co.touchlab.kermit.Logger
import io.ktor.client.HttpClient
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.consumeEach
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import warlockfe.warlock3.compose.ui.window.WindowRegistryFactory
import warlockfe.warlock3.core.client.WarlockClient
import warlockfe.warlock3.core.client.WarlockClientFactory
import warlockfe.warlock3.core.client.WarlockSocket
import warlockfe.warlock3.core.lichvm.LichVmApi
import warlockfe.warlock3.core.lichvm.LichVmControl
import warlockfe.warlock3.core.lichvm.LichVmDb3SyncHandler
import warlockfe.warlock3.core.lichvm.LichVmDb3SyncResult
import warlockfe.warlock3.core.lichvm.LichVmDb3SyncSettings
import warlockfe.warlock3.core.lichvm.LichVmLogFileHandler
import warlockfe.warlock3.core.lichvm.LichVmLogFileResult
import warlockfe.warlock3.core.lichvm.LichVmLogFileSettings
import warlockfe.warlock3.core.lichvm.LichVmResult
import warlockfe.warlock3.core.lichvm.LichVmStartRequest
import warlockfe.warlock3.core.lichvm.LichVmUploadException
import warlockfe.warlock3.core.lichvm.LichVmUploadPreparer
import warlockfe.warlock3.core.lichvm.LichVmUploadSettings
import warlockfe.warlock3.core.lichvm.LichVmUploads
import warlockfe.warlock3.core.lichvm.toLichVmDb3SyncSettings
import warlockfe.warlock3.core.lichvm.toLichVmLogFileSettings
import warlockfe.warlock3.core.lichvm.toLichVmUploadSettings
import warlockfe.warlock3.core.prefs.LichVmSettings
import warlockfe.warlock3.core.prefs.validateLichVmSettings
import warlockfe.warlock3.core.sge.SgeSettings
import warlockfe.warlock3.core.sge.StoredConnection
import warlockfe.warlock3.core.window.WindowRegistry
import warlockfe.warlock3.wrayth.network.LichVmException
import warlockfe.warlock3.wrayth.network.LichVmSocket
import warlockfe.warlock3.wrayth.network.LichVmStopResult
import kotlin.uuid.Uuid
import warlockfe.warlock3.core.lichvm.LichVmCharacter as CoreLichVmCharacter

internal class LichVmSession(
    val id: String,
    val websocketUrl: String,
    val token: String,
    private val deleteAction: suspend () -> Unit = {},
) {
    /** Deletes this session through the API instance and credential that created it. */
    suspend fun delete() = deleteAction()

    override fun toString(): String = "LichVmSession(id=$id, websocketUrl=<redacted>, token=<redacted>)"
}

// Not a data class: sal carries the SGE launch key and must not appear in generated toString output.
internal class LichVmCharacter(
    val name: String,
    val gameCode: String,
    val frontend: String,
    val sal: List<String>,
)

internal interface LichVmSessionApi {
    suspend fun createSession(settings: LichVmSettings): LichVmSession
}

internal interface LichVmAgent {
    suspend fun connect(session: LichVmSession)

    suspend fun start(
        character: LichVmCharacter,
        uploads: LichVmUploads,
    )

    suspend fun awaitStarted()

    suspend fun close()

    /**
     * Closes an abandoned or failed attempt without authorizing remote `lich.db3` sync-back.
     * Defaults to [close] for agents that cannot flush local state.
     */
    suspend fun abort() {
        close()
    }

    /** Configures optional sync-back of the remote `lich.db3` for this attempt. */
    suspend fun configureSyncBack(
        settings: LichVmDb3SyncSettings,
        handler: LichVmDb3SyncHandler,
    ) = Unit

    /** Configures optional streaming of remote Lich log files to a local directory. */
    suspend fun configureLogFiles(
        settings: LichVmLogFileSettings,
        handler: LichVmLogFileHandler,
    ) = Unit
}

internal class LichVmCreateException(
    val statusCode: Int,
) : Exception()

internal class LichVmAgentException(
    cause: Throwable? = null,
) : Exception(null, cause)

internal class LichVmLoginException(
    message: String,
) : Exception(message)

internal class LichVmConfigurationException(
    message: String,
) : Exception(message)

internal sealed interface LichVmAttemptResult<out T> {
    data class Success<T>(
        val value: T,
    ) : LichVmAttemptResult<T>

    data class Failure(
        val message: String,
    ) : LichVmAttemptResult<Nothing>
}

internal class LichVmClientHandle<T>(
    val value: T,
    val close: suspend () -> Unit,
)

/**
 * Runs one Lich VM connection attempt: local SGE login, cloud session provisioning, agent startup,
 * and client construction. It owns the provisioned session and agent until [createClient] returns
 * successfully; anything failing or cancelled before then closes the client, agent and session.
 */
internal class LichVmConnectionAttempt<T>(
    private val api: LichVmSessionApi,
    private val settings: LichVmSettings,
    private val login: suspend () -> List<String>,
    private val createAgent: () -> LichVmAgent,
    private val createClient: suspend (
        LichVmAgent,
    ) -> LichVmClientHandle<T>,
    private val uploadPreparer: LichVmUploadPreparer = LichVmUploadPreparer.NONE,
    private val uploadSettings: LichVmUploadSettings = LichVmUploadSettings(),
    private val cleanupTimeoutMillis: Long = 5_000L,
    private val db3SyncHandler: LichVmDb3SyncHandler = LichVmDb3SyncHandler.NONE,
    private val db3SyncSettings: LichVmDb3SyncSettings = LichVmDb3SyncSettings(),
    private val logFileHandler: LichVmLogFileHandler = LichVmLogFileHandler.NONE,
    private val logFileSettings: LichVmLogFileSettings = LichVmLogFileSettings(),
) {
    suspend fun connect(
        character: String,
        gameCode: String,
        onStatus: (String) -> Unit,
    ): LichVmAttemptResult<T> {
        var session: LichVmSession? = null
        var agent: LichVmAgent? = null
        var client: LichVmClientHandle<T>? = null
        var handedOff = false
        var uploads = LichVmUploads()
        var stage = Stage.UPLOAD
        var failureMessage: String? = null

        try {
            currentCoroutineContext().ensureActive()

            stage = Stage.UPLOAD
            uploads = uploadPreparer.prepare(uploadSettings)
            currentCoroutineContext().ensureActive()

            stage = Stage.LOGIN
            onStatus("Logging in to SGE...")

            val sal = login()

            if (sal.isEmpty()) {
                throw LichVmLoginException(
                    "SGE did not return game credentials.",
                )
            }

            currentCoroutineContext().ensureActive()

            stage = Stage.CREATE

            onStatus("Starting cloud session... (can take 10–30 s)")

            session = api.createSession(settings)

            currentCoroutineContext().ensureActive()

            stage = Stage.CONNECT

            onStatus("Connecting to the game...")

            agent = createAgent()
            agent.configureSyncBack(db3SyncSettings, db3SyncHandler)
            agent.configureLogFiles(logFileSettings, logFileHandler)
            agent.connect(session)

            currentCoroutineContext().ensureActive()

            stage = Stage.START

            agent.start(
                LichVmCharacter(
                    name = character,
                    gameCode = gameCode,
                    frontend = "stormfront",
                    sal = sal,
                ),
                uploads,
            )
            uploads = LichVmUploads()

            agent.awaitStarted()

            currentCoroutineContext().ensureActive()

            stage = Stage.CLIENT

            client = createClient(agent)
            // The handle is returned only once the caller owns the game; publication can cancel
            // this coroutine, and from here on cleanup must not touch the live connection.
            handedOff = true
            return LichVmAttemptResult.Success(client.value)
        } catch (e: CancellationException) {
            throw e
        } catch (e: LichVmLoginException) {
            failureMessage = e.message ?: "Could not log in to SGE."
        } catch (e: LichVmUploadException) {
            failureMessage = e.message ?: "Unable to prepare local Lich files."
        } catch (e: LichVmConfigurationException) {
            failureMessage = e.message ?: "Lich MicroVM is not configured."
        } catch (e: LichVmCreateException) {
            failureMessage = createFailureMessage(e.statusCode)
        } catch (_: LichVmAgentException) {
            failureMessage = "The Lich agent could not start the game."
        } catch (_: Exception) {
            currentCoroutineContext().ensureActive()
            failureMessage = stage.failureMessage
        } finally {
            if (!handedOff) {
                cleanup(
                    session = session,
                    agent = agent,
                    client = client,
                )
            }
        }
        // A cancel arriving during non-cancellable cleanup must not surface as a failure dialog.
        currentCoroutineContext().ensureActive()
        return LichVmAttemptResult.Failure(failureMessage ?: stage.failureMessage)
    }

    private suspend fun cleanup(
        session: LichVmSession?,
        agent: LichVmAgent?,
        client: LichVmClientHandle<T>?,
    ) {
        withContext(NonCancellable) {
            if (client != null) {
                bestEffort {
                    client.close()
                }
            }

            if (agent != null) {
                bestEffort {
                    agent.abort()
                }
            }

            if (session != null) {
                bestEffort {
                    session.delete()
                }
            }
        }
    }

    private suspend fun bestEffort(action: suspend () -> Unit) {
        try {
            withTimeoutOrNull(cleanupTimeoutMillis) {
                action()
            }
        } catch (_: Exception) {
            // Cleanup must not replace the original failure.
        }
    }

    private fun createFailureMessage(statusCode: Int): String =
        when (statusCode) {
            401 -> "Cloud authentication failed. Check your MicroVM control token."
            502 -> "The Lich MicroVM failed to start. Please try again."
            503 -> "The Lich MicroVM service is unavailable. Please try again later."
            504 -> "The Lich MicroVM timed out while starting."
            else -> "Could not start the Lich MicroVM session."
        }

    private enum class Stage(
        val failureMessage: String,
    ) {
        UPLOAD("Unable to prepare local Lich files."),
        LOGIN("Could not log in to SGE."),
        CREATE("Could not create the cloud session."),
        CONNECT("Could not connect to the cloud session."),
        START("The cloud connection closed before the game started."),
        CLIENT("Could not initialize the game client."),
    }
}

/**
 * Connects a saved Simutronics connection through the Lich VM cloud agent. The session, agent and
 * game client are owned by the attempt until the game is handed to [starter]; before that any
 * failure or cancellation closes them, including deleting the provisioned session when its id is
 * known. A reconnect runs the whole flow again, including a fresh SGE login and session.
 */
class LichVmConnectUseCase internal constructor(
    private val api: LichVmSessionApi,
    private val settingsProvider: () -> LichVmSettings,
    private val uploadPreparer: LichVmUploadPreparer,
    private val authenticate: suspend (SgeSettings, StoredConnection, String) -> List<String>,
    private val createAgent: () -> LichVmAgent,
    private val createGame: suspend (
        agent: LichVmAgent,
        reconnect: suspend () -> GameConnectResult,
        starter: GameStarter,
    ) -> LichVmClientHandle<Unit>,
    private val cleanupTimeoutMillis: Long = 5_000L,
    private val db3SyncHandler: LichVmDb3SyncHandler = LichVmDb3SyncHandler.NONE,
    private val logFileHandler: LichVmLogFileHandler = LichVmLogFileHandler.NONE,
) {
    suspend operator fun invoke(
        sgeSettings: SgeSettings,
        connection: StoredConnection,
        password: String,
        starter: GameStarter,
        onStatus: (String) -> Unit = {},
    ): GameConnectResult {
        // A fresh snapshot per attempt (including a reconnect) stays fixed for its duration.
        val settings =
            validateLichVmSettings(settingsProvider()).getOrElse {
                return GameConnectResult.Failure(it.message ?: "Could not use the Lich MicroVM settings.")
            }
        if (!settings.isConfigured) {
            return GameConnectResult.Failure("Configure the Lich MicroVM control-plane URL and API token in Settings.")
        }
        val propagateStatus: (String) -> Unit = { status -> onStatus(status) }
        val attempt =
            LichVmConnectionAttempt<Unit>(
                api = api,
                settings = settings,
                uploadPreparer = uploadPreparer,
                uploadSettings = settings.toLichVmUploadSettings(),
                login = {
                    authenticate(sgeSettings, connection, password)
                },
                createAgent = createAgent,
                db3SyncHandler = db3SyncHandler,
                db3SyncSettings = settings.toLichVmDb3SyncSettings(),
                logFileHandler = logFileHandler,
                logFileSettings = settings.toLichVmLogFileSettings(),
                createClient = { agent ->
                    createGame(
                        agent,
                        { invoke(sgeSettings, connection, password, starter, propagateStatus) },
                        starter,
                    )
                },
                cleanupTimeoutMillis = cleanupTimeoutMillis,
            )

        return when (
            val result =
                attempt.connect(
                    character = connection.character,
                    gameCode = connection.code,
                    onStatus = propagateStatus,
                )
        ) {
            is LichVmAttemptResult.Success -> GameConnectResult.Started
            is LichVmAttemptResult.Failure -> GameConnectResult.Failure(result.message)
        }
    }
}

/**
 * Adapter from the #153 control-plane client to the orchestration seam. The validated settings
 * snapshot supplied for one connection attempt is used to build the API and to delete the session
 * that attempt created, so a later settings change cannot switch deployments mid-attempt.
 */
internal class LichVmSessionApiAdapter(
    private val apiForBaseUrl: (String) -> LichVmApi,
) : LichVmSessionApi {
    override suspend fun createSession(settings: LichVmSettings): LichVmSession {
        val validated =
            validateLichVmSettings(settings)
                .getOrElse {
                    throw LichVmConfigurationException(
                        "Lich MicroVM is not configured correctly. Check the control-plane URL and API token in Settings.",
                    )
                }
        if (!validated.isConfigured) {
            throw LichVmConfigurationException(
                "Lich MicroVM is not configured. Set the control-plane URL and API token in Settings.",
            )
        }
        val token = validated.controlToken
        val baseUrl = validated.baseUrl

        val api = apiForBaseUrl(baseUrl)
        return when (val result = api.createSession(token)) {
            is LichVmResult.Success -> {
                val sessionId = result.value.sessionId
                LichVmSession(
                    id = sessionId,
                    websocketUrl = result.value.wsUrl,
                    token = result.value.token,
                    deleteAction = {
                        api.deleteSession(sessionId, token)
                    },
                )
            }

            LichVmResult.Unauthorized -> {
                throw LichVmCreateException(401)
            }

            LichVmResult.Disabled -> {
                throw LichVmCreateException(503)
            }

            is LichVmResult.Unavailable -> {
                throw LichVmCreateException(result.statusCode ?: 502)
            }

            LichVmResult.NotFound,
            is LichVmResult.Error,
            -> {
                throw LichVmCreateException(0)
            }
        }
    }
}

internal interface LichVmAgentTransport {
    val socket: WarlockSocket

    /** Appends the agent's sanitized log lines, including any buffered before startup, to [client]'s debug stream. */
    fun attachDebugOutput(client: WarlockClient)
}

/**
 * The #154 WebSocket transport behind the orchestration agent seam. [LichVmSocket.connect] already
 * owns the single frame reader, demultiplexes log/game frames and waits for `started`, so starting
 * the agent here opens the socket with the full start request and returns once startup completed.
 */
internal class LichVmSocketAgent(
    private val httpClient: () -> HttpClient,
    private val scope: CoroutineScope,
    private val onLog: (String) -> Unit = {},
    private val requestId: () -> String = { Uuid.random().toString() },
    private val onSyncWarning: (String) -> Unit = {},
    private val stopAckTimeoutMillis: Long = DEFAULT_STOP_ACK_TIMEOUT_MS,
) : LichVmAgent,
    LichVmAgentTransport {
    private val bufferedLogs = Channel<String>(Channel.UNLIMITED)
    private var debugJob: Job? = null
    private var session: LichVmSession? = null
    private var connectedSocket: LichVmSocket? = null
    private var syncSettings = LichVmDb3SyncSettings()
    private var syncHandler: LichVmDb3SyncHandler = LichVmDb3SyncHandler.NONE
    private var logFileSettings = LichVmLogFileSettings()
    private var logFileHandler: LichVmLogFileHandler = LichVmLogFileHandler.NONE

    override suspend fun configureSyncBack(
        settings: LichVmDb3SyncSettings,
        handler: LichVmDb3SyncHandler,
    ) {
        syncSettings = settings
        syncHandler = handler
    }

    override suspend fun configureLogFiles(
        settings: LichVmLogFileSettings,
        handler: LichVmLogFileHandler,
    ) {
        logFileSettings = settings
        logFileHandler = handler
    }

    override val socket: WarlockSocket
        get() = connectedSocket ?: throw LichVmAgentException()

    override fun attachDebugOutput(client: WarlockClient) {
        if (debugJob != null) return
        debugJob =
            scope.launch {
                val closed =
                    launch {
                        client.disconnected.first { it }
                        // Close for sending so already-queued startup logs still drain to Debug history.
                        bufferedLogs.close()
                    }
                try {
                    bufferedLogs.consumeEach { line ->
                        try {
                            client.appendDebug(line)
                        } catch (e: CancellationException) {
                            throw e
                        } catch (_: Exception) {
                        }
                    }
                } finally {
                    closed.cancel()
                }
            }
    }

    override suspend fun connect(session: LichVmSession) {
        this.session = session
    }

    override suspend fun start(
        character: LichVmCharacter,
        uploads: LichVmUploads,
    ) {
        val activeSession = session ?: throw LichVmAgentException()
        val request =
            LichVmStartRequest(
                requestId = requestId(),
                characters =
                    listOf(
                        CoreLichVmCharacter(
                            name = character.name,
                            gameCode = character.gameCode,
                            frontend = character.frontend,
                            sal = character.sal,
                        ),
                    ),
                scriptsTarGzBase64 = uploads.scriptsTarGzB64,
                lichDb3Base64 = uploads.lichDb3B64,
            )
        try {
            connectedSocket =
                LichVmSocket.connect(
                    client = httpClient(),
                    scope = scope,
                    wsUrl = activeSession.websocketUrl,
                    sessionToken = activeSession.token,
                    request = request,
                    onLog = { line ->
                        onLog(line)
                        bufferedLogs.trySend(line)
                    },
                    onLogFile = { logFile -> handleLogFile(logFile) },
                    onStopped = { outcome -> handleStopOutcome(outcome) },
                    stopAckTimeoutMillis = stopAckTimeoutMillis,
                )
        } catch (e: CancellationException) {
            currentCoroutineContext().ensureActive()
            throw LichVmAgentException(e)
        } catch (_: LichVmException) {
            throw LichVmAgentException()
        }
    }

    override suspend fun awaitStarted() {
        if (connectedSocket == null) throw LichVmAgentException()
    }

    override suspend fun close() {
        teardown { socket -> socket.closeAndAwait() }
    }

    override suspend fun abort() {
        teardown { socket -> socket.closeWithoutSyncAndAwait() }
    }

    private suspend fun teardown(closeSocket: suspend (LichVmSocket) -> Unit) {
        debugJob?.cancel()
        debugJob = null
        bufferedLogs.close()
        val socket = connectedSocket
        connectedSocket = null
        socket?.let { closeSocket(it) }
    }

    private suspend fun handleStopOutcome(outcome: LichVmStopResult) {
        val settings = syncSettings
        val path = settings.databasePath?.trim()?.takeIf { it.isNotEmpty() }
        if (!settings.enabled || path == null) return
        val activeSettings = settings.copy(databasePath = path)
        when (outcome) {
            is LichVmStopResult.Stopped -> {
                // Only an explicit clean shutdown may replace local state; an abandoned attempt
                // still stops the remote session but must leave the local database untouched.
                if (!outcome.cleanShutdown) return
                val payload = outcome.lichDb3Base64
                if (payload == null) {
                    warnSync("The remote Lich session did not return lich.db3; the local database was not changed.")
                    return
                }
                when (val result = syncHandler.sync(activeSettings, payload)) {
                    LichVmDb3SyncResult.Written,
                    LichVmDb3SyncResult.Skipped,
                    -> {
                        Unit
                    }

                    is LichVmDb3SyncResult.Rejected -> {
                        warnSync(
                            "The remote lich.db3 was rejected: ${result.message}. The local lich.db3 was not changed.",
                        )
                    }

                    is LichVmDb3SyncResult.Failed -> {
                        warnSync(
                            "The remote lich.db3 could not be saved: ${result.message}. The local lich.db3 was not changed.",
                        )
                    }
                }
            }

            LichVmStopResult.TimedOut -> {
                warnSync(
                    "The remote Lich session did not acknowledge stop; changes to lich.db3 were not synchronized. " +
                        "The local lich.db3 was not changed.",
                )
            }

            LichVmStopResult.Disconnected -> {
                warnSync(
                    "The remote Lich session disconnected before lich.db3 could be synchronized. " +
                        "The local lich.db3 was not changed.",
                )
            }
        }
    }

    private suspend fun handleLogFile(logFile: LichVmControl.LogFile) {
        try {
            when (val result = logFileHandler.write(logFileSettings, logFile.path, logFile.dataB64)) {
                LichVmLogFileResult.Written,
                LichVmLogFileResult.Skipped,
                -> {
                    Unit
                }

                is LichVmLogFileResult.Rejected -> {
                    logger.w { "Lich MicroVM log chunk was rejected: ${result.message}" }
                }

                is LichVmLogFileResult.Failed -> {
                    logger.w { "Lich MicroVM log chunk could not be saved: ${result.message}" }
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            logger.w { "Lich MicroVM log file writer failed" }
        }
    }

    private fun warnSync(message: String) {
        logger.w { message }
        try {
            onSyncWarning(message)
        } catch (_: Exception) {
        }
    }

    private companion object {
        const val DEFAULT_STOP_ACK_TIMEOUT_MS = 10_000L
        val logger = Logger.withTag("LichVmSocketAgent")
    }
}

internal suspend fun <C : Any, T> createOwnedClient(
    create: suspend () -> C,
    close: suspend (C) -> Unit,
    initialize: suspend (C) -> T,
): LichVmClientHandle<T> {
    val client = create()
    try {
        val value = initialize(client)

        // Ownership transfers only after initialize completed, which for a game means the starter
        // published it; publication itself may cancel the caller, so cancellation is not rechecked.
        return LichVmClientHandle(
            value = value,
            close = {
                close(client)
            },
        )
    } catch (e: Throwable) {
        withContext(NonCancellable) {
            try {
                withTimeoutOrNull(5_000L) {
                    close(client)
                }
            } catch (_: Exception) {
                // Preserve initialization failure or cancellation.
            }
        }
        throw e
    }
}

private class CreatedLichVmGame(
    val client: WarlockClient,
    val windowRegistry: WindowRegistry,
)

internal suspend fun createLichVmGameHandle(
    agent: LichVmAgent,
    reconnect: suspend () -> GameConnectResult,
    starter: GameStarter,
    warlockClientFactory: WarlockClientFactory,
    windowRegistryFactory: WindowRegistryFactory,
): LichVmClientHandle<Unit> {
    val transport = agent as? LichVmAgentTransport ?: throw LichVmAgentException()
    val socket = transport.socket
    return createOwnedClient(
        create = {
            val windowRegistry = windowRegistryFactory.create()
            try {
                val client =
                    warlockClientFactory.createClient(
                        windowRegistry = windowRegistry,
                        socket = socket,
                    )
                CreatedLichVmGame(client, windowRegistry)
            } catch (e: Throwable) {
                withContext(NonCancellable) {
                    try {
                        windowRegistry.close()
                    } catch (_: Exception) {
                    }
                }
                throw e
            }
        },
        close = { game ->
            game.client.close()
            game.windowRegistry.close()
        },
        initialize = { game ->
            val started =
                starter.start(
                    GameConnection(
                        client = game.client,
                        windowRegistry = game.windowRegistry,
                        key = "",
                        reconnect = reconnect,
                        remote = true,
                    ),
                )
            // The starter publishes the game itself; its refusal means we still own everything and
            // must let the attempt clean up the agent and session.
            if (!started) throw LichVmAgentException()
            transport.attachDebugOutput(game.client)
        },
    )
}
