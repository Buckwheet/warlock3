package warlockfe.warlock3.compose

import io.ktor.client.HttpClient
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import warlockfe.warlock3.compose.ui.window.WindowRegistryFactory
import warlockfe.warlock3.core.client.WarlockClient
import warlockfe.warlock3.core.client.WarlockClientFactory
import warlockfe.warlock3.core.client.WarlockSocket
import warlockfe.warlock3.core.lichvm.LichVmApi
import warlockfe.warlock3.core.lichvm.LichVmResult
import warlockfe.warlock3.core.lichvm.LichVmStartRequest
import warlockfe.warlock3.core.sge.SgeSettings
import warlockfe.warlock3.core.sge.StoredConnection
import warlockfe.warlock3.core.window.WindowRegistry
import warlockfe.warlock3.wrayth.network.LichVmException
import warlockfe.warlock3.wrayth.network.LichVmSocket
import kotlin.uuid.Uuid
import warlockfe.warlock3.core.lichvm.LichVmCharacter as CoreLichVmCharacter

internal class LichVmSession(
    val id: String,
    val websocketUrl: String,
    val token: String,
) {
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
    suspend fun createSession(): LichVmSession

    suspend fun deleteSession(sessionId: String)
}

internal interface LichVmAgent {
    suspend fun connect(session: LichVmSession)

    suspend fun start(character: LichVmCharacter)

    suspend fun awaitStarted()

    suspend fun close()
}

internal class LichVmCreateException(
    val statusCode: Int,
) : Exception()

internal class LichVmAgentException : Exception()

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
    private val login: suspend () -> List<String>,
    private val createAgent: () -> LichVmAgent,
    private val createClient: suspend (
        LichVmAgent,
    ) -> LichVmClientHandle<T>,
    private val cleanupTimeoutMillis: Long = 5_000L,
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
        var stage = Stage.LOGIN

        try {
            currentCoroutineContext().ensureActive()

            onStatus("Logging in to SGE...")

            val sal = login()

            if (sal.isEmpty()) {
                return LichVmAttemptResult.Failure(
                    "SGE did not return game credentials.",
                )
            }

            currentCoroutineContext().ensureActive()

            stage = Stage.CREATE

            onStatus("Starting cloud session... (can take 10–30 s)")

            session = api.createSession()

            currentCoroutineContext().ensureActive()

            stage = Stage.CONNECT

            onStatus("Connecting to the game...")

            agent = createAgent()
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
            )

            agent.awaitStarted()

            currentCoroutineContext().ensureActive()

            stage = Stage.CLIENT

            client = createClient(agent)

            currentCoroutineContext().ensureActive()

            val result = LichVmAttemptResult.Success(client.value)

            handedOff = true

            return result
        } catch (e: CancellationException) {
            throw e
        } catch (e: LichVmLoginException) {
            return LichVmAttemptResult.Failure(e.message ?: "Could not log in to SGE.")
        } catch (e: LichVmConfigurationException) {
            return LichVmAttemptResult.Failure(e.message ?: "Lich VM is not configured.")
        } catch (e: LichVmCreateException) {
            return LichVmAttemptResult.Failure(
                createFailureMessage(e.statusCode),
            )
        } catch (_: LichVmAgentException) {
            return LichVmAttemptResult.Failure(
                "The Lich agent could not start the game.",
            )
        } catch (_: Exception) {
            currentCoroutineContext().ensureActive()

            return LichVmAttemptResult.Failure(
                stage.failureMessage,
            )
        } finally {
            if (!handedOff) {
                cleanup(
                    session = session,
                    agent = agent,
                    client = client,
                )
            }
        }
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
                    agent.close()
                }
            }

            if (session != null) {
                bestEffort {
                    api.deleteSession(session.id)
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
            401 -> "Cloud authentication failed. Check your control token."
            502 -> "The cloud session failed to start. Please try again."
            503 -> "The cloud service is unavailable. Please try again later."
            504 -> "The cloud session timed out while starting."
            else -> "Could not create the cloud session."
        }

    private enum class Stage(
        val failureMessage: String,
    ) {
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
    private val authenticate: suspend (SgeSettings, StoredConnection, String) -> List<String>,
    private val createAgent: () -> LichVmAgent,
    private val createGame: suspend (
        agent: LichVmAgent,
        reconnect: suspend () -> GameConnectResult,
        starter: GameStarter,
    ) -> LichVmClientHandle<Unit>,
    private val cleanupTimeoutMillis: Long = 5_000L,
) {
    suspend operator fun invoke(
        sgeSettings: SgeSettings,
        connection: StoredConnection,
        password: String,
        starter: GameStarter,
        onStatus: (String) -> Unit = {},
    ): GameConnectResult {
        val propagateStatus: (String) -> Unit = { status -> onStatus(status) }
        val attempt =
            LichVmConnectionAttempt<Unit>(
                api = api,
                login = {
                    authenticate(sgeSettings, connection, password)
                },
                createAgent = createAgent,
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
 * Adapter from the #153 control-plane client to the orchestration seam. The control token and base
 * URL are resolved at call time so changes to the settings take effect on the next connection.
 */
internal class LichVmSessionApiAdapter(
    private val apiForBaseUrl: (String) -> LichVmApi,
    private val controlTokenProvider: () -> String?,
    private val baseUrlProvider: () -> String?,
) : LichVmSessionApi {
    override suspend fun createSession(): LichVmSession {
        val token = controlTokenProvider()?.trim().orEmpty()
        val baseUrl = baseUrlProvider()?.trim().orEmpty()
        if (token.isEmpty() || baseUrl.isEmpty()) {
            throw LichVmConfigurationException(
                "Lich VM is not configured. Set the Lich VM control token and URL.",
            )
        }

        return when (val result = apiForBaseUrl(baseUrl).createSession(token)) {
            is LichVmResult.Success -> {
                LichVmSession(
                    id = result.value.sessionId,
                    websocketUrl = result.value.wsUrl,
                    token = result.value.token,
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

    override suspend fun deleteSession(sessionId: String) {
        val token = controlTokenProvider()?.trim().orEmpty()
        val baseUrl = baseUrlProvider()?.trim().orEmpty()
        if (token.isEmpty() || baseUrl.isEmpty()) return
        apiForBaseUrl(baseUrl).deleteSession(sessionId, token)
    }
}

internal interface LichVmAgentTransport {
    val socket: WarlockSocket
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
) : LichVmAgent,
    LichVmAgentTransport {
    private var session: LichVmSession? = null
    private var connectedSocket: LichVmSocket? = null

    override val socket: WarlockSocket
        get() = connectedSocket ?: throw LichVmAgentException()

    override suspend fun connect(session: LichVmSession) {
        this.session = session
    }

    override suspend fun start(character: LichVmCharacter) {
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
            )
        try {
            connectedSocket =
                LichVmSocket.connect(
                    client = httpClient(),
                    scope = scope,
                    wsUrl = activeSession.websocketUrl,
                    sessionToken = activeSession.token,
                    request = request,
                    onLog = onLog,
                )
        } catch (e: CancellationException) {
            currentCoroutineContext().ensureActive()
            throw LichVmAgentException()
        } catch (_: LichVmException) {
            throw LichVmAgentException()
        }
    }

    override suspend fun awaitStarted() {
        if (connectedSocket == null) throw LichVmAgentException()
    }

    override suspend fun close() {
        connectedSocket?.close()
        connectedSocket = null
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

        currentCoroutineContext().ensureActive()

        // Ownership transfers only after initialize completed and the caller is still active.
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
    val socket = (agent as? LichVmAgentTransport)?.socket ?: throw LichVmAgentException()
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
            starter.start(
                GameConnection(
                    client = game.client,
                    windowRegistry = game.windowRegistry,
                    key = "",
                    reconnect = reconnect,
                    remote = true,
                ),
            )
        },
    )
}
