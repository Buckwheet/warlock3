package warlockfe.warlock3.core.webui

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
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

    private var transport: LichWebUiTransport? = null
    private var receiveJob: Job? = null

    suspend fun connect(
        scope: CoroutineScope,
        url: String,
    ) {
        receiveJob?.cancelAndJoin()
        receiveJob = null
        val previous = transport
        transport = null
        if (previous != null) {
            try {
                previous.close()
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                // The previous transport is being replaced; its close failure does not affect the new connection.
            }
        }

        _connectionState.value = LichWebUiConnectionState.Connecting
        val opened =
            try {
                openTransport(url)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                _connectionState.value = LichWebUiConnectionState.Failed(e.message ?: "Connection failed")
                return
            }
        transport = opened
        receiveJob = scope.launch { receiveLoop(opened) }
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
        val job = receiveJob
        receiveJob = null
        val currentTransport = transport
        transport = null
        try {
            job?.cancelAndJoin()
        } finally {
            try {
                currentTransport?.close()
            } finally {
                _connectionState.value = LichWebUiConnectionState.Disconnected
                _activeRender.value = null
            }
        }
    }

    private suspend fun sendMessage(message: WebUiClientMessage) {
        val currentTransport = transport ?: throw IllegalStateException("Not connected")
        currentTransport.send(LichWebUiCodec.encodeClientMessage(message))
    }

    private suspend fun receiveLoop(activeTransport: LichWebUiTransport) {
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
                    applyMessage(message)
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            _connectionState.value = LichWebUiConnectionState.Failed(e.message ?: "Connection error")
        }
    }

    private fun applyMessage(message: WebUiServerMessage) {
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
