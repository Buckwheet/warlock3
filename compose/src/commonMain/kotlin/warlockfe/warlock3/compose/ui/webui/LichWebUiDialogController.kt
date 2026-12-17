package warlockfe.warlock3.compose.ui.webui

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.flow.updateAndGet
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.JsonElement
import warlockfe.warlock3.core.webui.LichWebUiClient
import warlockfe.warlock3.core.webui.LichWebUiConnectionState
import warlockfe.warlock3.core.webui.WebUiPageDescriptor
import warlockfe.warlock3.core.webui.WebUiServerMessage

data class LichWebUiDialogState(
    val isOpen: Boolean = false,
    val url: String = "",
    val connectionState: LichWebUiConnectionState = LichWebUiConnectionState.Disconnected,
    val pages: List<WebUiPageDescriptor> = emptyList(),
    val selectedPageAddress: String? = null,
    val activeRender: WebUiServerMessage.Render? = null,
    val lastRefusal: WebUiServerMessage.Refusal? = null,
    val lastPageClosed: WebUiServerMessage.PageClosed? = null,
)

class LichWebUiDialogController(
    private val client: LichWebUiClient,
    private val scope: CoroutineScope,
) {
    private val _state = MutableStateFlow(LichWebUiDialogState())
    val state: StateFlow<LichWebUiDialogState> = _state.asStateFlow()

    private val session = MutableStateFlow(0L)
    private val handshakeSession = MutableStateFlow(0L)

    // Teardown must still reach the transport when the caller cancels [scope].
    private val cleanupScope =
        CoroutineScope(scope.coroutineContext.minusKey(Job) + SupervisorJob())

    private val clientLock = Mutex()
    private val pageSwitchLock = Mutex()
    private var observerJob: Job? = null
    private var connectJob: Job? = null
    private var lastDetached: Pair<String, Int>? = null

    fun open(url: String) {
        val currentSession = session.updateAndGet { it + 1 }
        handshakeSession.value = 0L
        observerJob?.cancel()
        observerJob = null
        connectJob?.cancel()
        connectJob = null
        lastDetached = null
        _state.update {
            it.copy(
                isOpen = true,
                url = url,
                selectedPageAddress = null,
            )
        }
        observerJob = scope.launch { observeClient(currentSession) }
        connectJob =
            scope.launch {
                try {
                    clientLock.withLock { client.connect(scope, url) }
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    return@launch
                }
                if (session.value == currentSession) {
                    handshakeSession.value = currentSession
                }
            }
    }

    fun selectPage(address: String) {
        if (_state.value.selectedPageAddress == address) {
            return
        }
        _state.update { it.copy(selectedPageAddress = address) }
        if (client.connectionState.value !is LichWebUiConnectionState.Connected) {
            return
        }
        val currentSession = session.value
        scope.launch {
            pageSwitchLock.withLock {
                if (!isActiveSession(currentSession)) return@withLock
                if (_state.value.selectedPageAddress != address) return@withLock
                try {
                    val render = client.activeRender.value
                    if (render != null && render.page != address) {
                        val key = render.page to render.generation
                        if (lastDetached != key) {
                            lastDetached = key
                            if (!isActiveSession(currentSession)) return@withLock
                            client.detach(render.page, render.generation)
                        }
                    }
                    if (!isActiveSession(currentSession)) return@withLock
                    if (_state.value.selectedPageAddress != address) return@withLock
                    client.attach(address)
                } catch (e: CancellationException) {
                    throw e
                } catch (_: IllegalStateException) {
                    // The transport disconnected while switching pages.
                }
            }
        }
    }

    fun dispatchEvent(
        cid: String,
        event: String,
        payload: JsonElement? = null,
    ) {
        val render = client.activeRender.value ?: return
        val currentSession = session.value
        scope.launch {
            if (!isActiveSession(currentSession)) return@launch
            try {
                client.sendEvent(
                    page = render.page,
                    cid = cid,
                    event = event,
                    generation = render.generation,
                    payload = payload,
                )
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                // The render is no longer attached; drop the event.
            }
        }
    }

    fun close() {
        val closingSession = session.updateAndGet { it + 1 }
        handshakeSession.value = 0L
        _state.update {
            it.copy(
                isOpen = false,
                selectedPageAddress = null,
            )
        }
        lastDetached = null
        observerJob?.cancel()
        observerJob = null
        val pendingConnect = connectJob
        connectJob = null
        pendingConnect?.cancel()
        cleanupScope.launch {
            pendingConnect?.cancelAndJoin()
            var disconnected = false
            clientLock.withLock {
                if (session.value == closingSession) {
                    try {
                        client.disconnect()
                    } catch (e: CancellationException) {
                        throw e
                    } catch (_: Exception) {
                        // Teardown already ran; nothing else to clean up.
                    }
                    disconnected = true
                }
            }
            if (!disconnected) return@launch
            _state.update { current ->
                if (current.isOpen || session.value != closingSession) {
                    current
                } else {
                    current.copy(
                        connectionState = client.connectionState.value,
                        pages = client.pages.value,
                        activeRender = client.activeRender.value,
                        lastRefusal = client.lastRefusal.value,
                        lastPageClosed = client.lastPageClosed.value,
                    )
                }
            }
        }
    }

    private fun isActiveSession(sessionId: Long): Boolean = session.value == sessionId

    private data class ClientSnapshot(
        val connectionState: LichWebUiConnectionState,
        val pages: List<WebUiPageDescriptor>,
        val activeRender: WebUiServerMessage.Render?,
        val lastRefusal: WebUiServerMessage.Refusal?,
        val lastPageClosed: WebUiServerMessage.PageClosed?,
    )

    private suspend fun observeClient(observerSession: Long) {
        val clientState =
            combine(
                client.connectionState,
                client.pages,
                client.activeRender,
                client.lastRefusal,
                client.lastPageClosed,
            ) { connectionState, pages, activeRender, lastRefusal, lastPageClosed ->
                ClientSnapshot(connectionState, pages, activeRender, lastRefusal, lastPageClosed)
            }
        combine(clientState, handshakeSession) { snapshot, readySession ->
            snapshot to (readySession == observerSession)
        }.collect { (snapshot, handshakeReady) ->
            if (session.value != observerSession) return@collect
            _state.update { current ->
                if (session.value != observerSession) {
                    current
                } else {
                    current.copy(
                        connectionState = snapshot.connectionState,
                        pages = snapshot.pages,
                        activeRender = snapshot.activeRender,
                        lastRefusal = snapshot.lastRefusal,
                        lastPageClosed = snapshot.lastPageClosed,
                    )
                }
            }
            maybeAutoAttach(observerSession, snapshot, handshakeReady)
        }
    }

    private fun maybeAutoAttach(
        observerSession: Long,
        snapshot: ClientSnapshot,
        handshakeReady: Boolean,
    ) {
        if (!handshakeReady) return
        if (!isActiveSession(observerSession)) return
        if (!_state.value.isOpen) return
        if (snapshot.connectionState !is LichWebUiConnectionState.Connected) return
        if (snapshot.pages.isEmpty()) return
        // The combined snapshot can lag behind a replacement connection: recheck the live
        // connection and pages so we never record a stale selection while it is still Connecting.
        if (client.connectionState.value !is LichWebUiConnectionState.Connected) return
        val livePages = client.pages.value
        if (livePages.isEmpty()) return
        val selected = _state.value.selectedPageAddress
        if (selected != null && livePages.any { it.address == selected }) return
        selectPage(livePages.first().address)
    }
}
