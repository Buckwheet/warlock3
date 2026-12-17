package warlockfe.warlock3.core.webui

import io.ktor.client.HttpClient
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonElement

interface LichWebUiTransport {
    val incoming: Flow<String>

    suspend fun send(text: String)

    suspend fun close()
}

sealed interface LichWebUiConnectionState {
    data object Disconnected : LichWebUiConnectionState

    data object Connecting : LichWebUiConnectionState

    data class Connected(
        val viewer: String,
        val contractVersion: Int,
    ) : LichWebUiConnectionState

    data class Failed(
        val message: String,
    ) : LichWebUiConnectionState
}

class LichWebUiClient(
    private val openTransport: suspend (String) -> LichWebUiTransport,
) {
    /**
     * Creates a client that opens Lich WebUI transports over WebSockets using [httpClient].
     * [httpClient] must have the `WebSockets` plugin installed.
     */
    constructor(httpClient: HttpClient) : this(openTransport = { url -> KtorLichWebUiTransport.open(httpClient, url) })

    private val _connectionState = MutableStateFlow<LichWebUiConnectionState>(LichWebUiConnectionState.Disconnected)
    val connectionState: StateFlow<LichWebUiConnectionState> = _connectionState.asStateFlow()

    private val _pages = MutableStateFlow<List<WebUiPageDescriptor>>(emptyList())
    val pages: StateFlow<List<WebUiPageDescriptor>> = _pages.asStateFlow()

    private val _activeRender = MutableStateFlow<WebUiServerMessage.Render?>(null)
    val activeRender: StateFlow<WebUiServerMessage.Render?> = _activeRender.asStateFlow()

    private val _lastRefusal = MutableStateFlow<WebUiServerMessage.Refusal?>(null)
    val lastRefusal: StateFlow<WebUiServerMessage.Refusal?> = _lastRefusal.asStateFlow()

    private val _lastPageClosed = MutableStateFlow<WebUiServerMessage.PageClosed?>(null)
    val lastPageClosed: StateFlow<WebUiServerMessage.PageClosed?> = _lastPageClosed.asStateFlow()

    private val mutex = Mutex()
    private var epoch = 0L
    private var transport: LichWebUiTransport? = null
    private var receiveJob: Job? = null

    private data class RetiredSession(
        val epoch: Long,
        val receiveJob: Job?,
        val transport: LichWebUiTransport?,
    )

    private fun retireSessionLocked(): RetiredSession {
        val nextEpoch = ++epoch
        val job = receiveJob
        receiveJob = null
        val currentTransport = transport
        transport = null
        _activeRender.value = null
        return RetiredSession(nextEpoch, job, currentTransport)
    }

    suspend fun connect(
        scope: CoroutineScope,
        url: String,
    ) {
        val retired = mutex.withLock { retireSessionLocked() }
        val attempt = retired.epoch
        retired.receiveJob?.cancel()
        try {
            retired.transport?.let { closeReplacedTransport(it) }
        } finally {
            retired.receiveJob?.join()
        }

        val proceed =
            mutex.withLock {
                if (epoch == attempt) {
                    _connectionState.value = LichWebUiConnectionState.Connecting
                    true
                } else {
                    false
                }
            }
        if (!proceed) {
            return
        }

        val opened =
            try {
                openTransport(url)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                mutex.withLock {
                    if (epoch == attempt) {
                        _connectionState.value = LichWebUiConnectionState.Failed(e.message ?: "Connection failed")
                    }
                }
                return
            }

        var installed = false
        try {
            mutex.withLock {
                if (epoch == attempt) {
                    transport = opened
                    receiveJob = scope.launch { receiveLoop(opened, attempt) }
                    installed = true
                }
            }
        } finally {
            if (!installed) {
                closeReplacedTransport(opened)
            }
        }
    }

    private suspend fun closeReplacedTransport(transport: LichWebUiTransport) {
        withContext(NonCancellable) {
            try {
                transport.close()
            } catch (_: Exception) {
                // The transport is being discarded; its close failure does not affect the current connection.
            }
        }
    }

    suspend fun attach(
        page: String,
        version: Int = 1,
        resume: String? = null,
    ) {
        sendMessage(WebUiClientMessage.Attach(page, version, resume))
    }

    suspend fun detach(
        page: String,
        generation: Int,
    ) {
        sendMessage(WebUiClientMessage.Detach(page, generation))
    }

    suspend fun sendEvent(
        page: String,
        cid: String,
        event: String,
        generation: Int,
        payload: JsonElement? = null,
        submission: Map<String, JsonElement>? = null,
        request: String? = null,
    ) {
        sendMessage(WebUiClientMessage.Event(page, cid, event, generation, payload, submission, request))
    }

    suspend fun disconnect() {
        withContext(NonCancellable) {
            val retired = mutex.withLock { retireSessionLocked() }
            try {
                retired.receiveJob?.cancel()
                try {
                    retired.transport?.close()
                } finally {
                    retired.receiveJob?.join()
                }
            } finally {
                mutex.withLock {
                    if (epoch == retired.epoch) {
                        _connectionState.value = LichWebUiConnectionState.Disconnected
                    }
                }
            }
        }
    }

    private suspend fun sendMessage(message: WebUiClientMessage) {
        val currentTransport = transport ?: throw IllegalStateException("Not connected")
        currentTransport.send(LichWebUiCodec.encodeClientMessage(message))
    }

    private suspend fun receiveLoop(
        activeTransport: LichWebUiTransport,
        attempt: Long,
    ) {
        try {
            activeTransport.incoming.collect { text ->
                val message =
                    try {
                        LichWebUiCodec.decodeServerMessage(text)
                    } catch (e: CancellationException) {
                        throw e
                    } catch (_: Exception) {
                        null
                    }
                if (message != null) {
                    applyMessage(attempt, message)
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            mutex.withLock {
                if (epoch == attempt) {
                    _connectionState.value = LichWebUiConnectionState.Failed(e.message ?: "Connection error")
                }
            }
        }
    }

    private suspend fun applyMessage(
        attempt: Long,
        message: WebUiServerMessage,
    ) {
        mutex.withLock {
            if (epoch != attempt) {
                return
            }
            when (message) {
                is WebUiServerMessage.Hello -> {
                    _connectionState.value =
                        LichWebUiConnectionState.Connected(message.viewer, message.contractVersion)
                    _pages.value = message.pages
                }

                is WebUiServerMessage.Pages -> {
                    _pages.value = message.pages
                }

                is WebUiServerMessage.Render -> {
                    _activeRender.value = message
                }

                is WebUiServerMessage.PageClosed -> {
                    _lastPageClosed.value = message
                    if (_activeRender.value?.page == message.page) {
                        _activeRender.value = null
                    }
                }

                is WebUiServerMessage.Refusal -> {
                    _lastRefusal.value = message
                }
            }
        }
    }
}
