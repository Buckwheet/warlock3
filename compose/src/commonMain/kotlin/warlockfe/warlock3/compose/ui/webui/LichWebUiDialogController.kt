package warlockfe.warlock3.compose.ui.webui

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.ExperimentalForInheritanceCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.FlowCollector
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.getAndUpdate
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.merge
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
import kotlin.coroutines.ContinuationInterceptor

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
    private data class ControllerState(
        val sessionId: Long = 0L,
        val handshakeReady: Boolean = false,
        val disposed: Boolean = false,
        val dialog: LichWebUiDialogState = LichWebUiDialogState(),
    )

    private val controllerState = MutableStateFlow(ControllerState())

    @OptIn(ExperimentalForInheritanceCoroutinesApi::class)
    val state: StateFlow<LichWebUiDialogState> =
        object : StateFlow<LichWebUiDialogState> {
            override val replayCache: List<LichWebUiDialogState>
                get() = listOf(value)
            override val value: LichWebUiDialogState
                get() = controllerState.value.dialog

            override suspend fun collect(collector: FlowCollector<LichWebUiDialogState>): Nothing {
                controllerState.map { it.dialog }.distinctUntilChanged().collect(collector)
                error("StateFlow collection cannot complete")
            }
        }

    // Serialize Hello application on the client's receiveLoop with observeClient/auto-attach
    // so Connected and its pages are always observed together as one coherent update.
    @OptIn(ExperimentalCoroutinesApi::class)
    private val serializedDispatcher: CoroutineDispatcher =
        when (val interceptor = scope.coroutineContext[ContinuationInterceptor]) {
            null -> Dispatchers.Default.limitedParallelism(1)
            Dispatchers.Unconfined -> Dispatchers.Unconfined
            is CoroutineDispatcher -> interceptor.limitedParallelism(1)
            else -> Dispatchers.Default.limitedParallelism(1)
        }
    private val clientScope = CoroutineScope(scope.coroutineContext + serializedDispatcher)

    // Teardown must still reach the transport when the caller cancels [scope].
    private val cleanupScope =
        CoroutineScope(scope.coroutineContext.minusKey(Job) + SupervisorJob())

    private val clientLock = Mutex()
    private val pageSwitchLock = Mutex()
    private var observerJob: Job? = null
    private var connectJob: Job? = null
    private var lastDetached: Triple<Long, String, Int>? = null

    fun open(url: String) {
        val next =
            controllerState.updateAndGet { current ->
                if (current.disposed) {
                    current
                } else {
                    current.copy(
                        sessionId = current.sessionId + 1,
                        handshakeReady = false,
                        dialog =
                            current.dialog.copy(
                                isOpen = true,
                                url = url,
                                selectedPageAddress = null,
                            ),
                    )
                }
            }
        if (next.disposed) return
        val currentSession = next.sessionId
        observerJob?.cancel()
        observerJob = null
        connectJob?.cancel()
        connectJob = null
        observerJob = scope.launch(serializedDispatcher) { observeClient(currentSession) }
        connectJob =
            scope.launch(serializedDispatcher) {
                try {
                    clientLock.withLock { client.connect(clientScope, url) }
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    return@launch
                }
                controllerState.update { current ->
                    if (current.sessionId == currentSession) {
                        current.copy(handshakeReady = true)
                    } else {
                        current
                    }
                }
            }
    }

    fun selectPage(address: String) {
        val prev =
            controllerState.getAndUpdate { current ->
                if (!current.dialog.isOpen || current.dialog.selectedPageAddress == address) {
                    current
                } else {
                    current.copy(dialog = current.dialog.copy(selectedPageAddress = address))
                }
            }
        if (!prev.dialog.isOpen || prev.dialog.selectedPageAddress == address) {
            return
        }
        if (client.connectionState.value !is LichWebUiConnectionState.Connected) {
            return
        }
        launchPageSwitch(prev.sessionId, address)
    }

    private fun launchPageSwitch(
        expectedSession: Long,
        address: String,
    ) {
        scope.launch {
            pageSwitchLock.withLock {
                if (!isActiveSession(expectedSession)) return@withLock
                if (controllerState.value.dialog.selectedPageAddress != address) return@withLock
                try {
                    val render = client.activeRender.value
                    if (render != null && render.page != address) {
                        val key = Triple(expectedSession, render.page, render.generation)
                        if (lastDetached != key) {
                            lastDetached = key
                            if (!isActiveSession(expectedSession)) return@withLock
                            client.detach(render.page, render.generation)
                        }
                    }
                    if (!isActiveSession(expectedSession)) return@withLock
                    if (controllerState.value.dialog.selectedPageAddress != address) return@withLock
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
        val snapshot = controllerState.value
        if (!snapshot.dialog.isOpen || !snapshot.handshakeReady) return
        val render = client.activeRender.value ?: return
        val expectedSession = snapshot.sessionId
        scope.launch {
            if (!isActiveSession(expectedSession)) return@launch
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

    fun close() = closeInternal(markDisposed = false)

    fun dispose() = closeInternal(markDisposed = true)

    private fun closeInternal(markDisposed: Boolean) {
        val closing =
            controllerState.updateAndGet { current ->
                current.copy(
                    sessionId = current.sessionId + 1,
                    handshakeReady = false,
                    disposed = current.disposed || markDisposed,
                    dialog =
                        current.dialog.copy(
                            isOpen = false,
                            selectedPageAddress = null,
                        ),
                )
            }
        val closingSession = closing.sessionId
        observerJob?.cancel()
        observerJob = null
        val pendingConnect = connectJob
        connectJob = null
        pendingConnect?.cancel()
        cleanupScope.launch {
            pendingConnect?.cancelAndJoin()
            var disconnected = false
            clientLock.withLock {
                if (controllerState.value.sessionId == closingSession) {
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
            controllerState.update { current ->
                if (current.dialog.isOpen || current.sessionId != closingSession) {
                    current
                } else {
                    current.copy(
                        dialog =
                            current.dialog.copy(
                                connectionState = client.connectionState.value,
                                pages = client.pages.value,
                                activeRender = client.activeRender.value,
                                lastRefusal = client.lastRefusal.value,
                                lastPageClosed = client.lastPageClosed.value,
                            ),
                    )
                }
            }
        }
    }

    private fun isActiveSession(sessionId: Long): Boolean = controllerState.value.sessionId == sessionId

    private suspend fun observeClient(observerSession: Long) {
        val handshakeFlow =
            controllerState
                .map { it.sessionId == observerSession && it.handshakeReady }
                .distinctUntilChanged()
        merge(
            client.connectionState,
            client.pages,
            client.activeRender,
            client.lastRefusal,
            client.lastPageClosed,
            handshakeFlow,
        ).conflate().collect {
            if (!isActiveSession(observerSession)) return@collect
            val connectionState = client.connectionState.value
            val pages = client.pages.value
            val activeRender = client.activeRender.value
            val lastRefusal = client.lastRefusal.value
            val lastPageClosed = client.lastPageClosed.value
            val updated =
                controllerState.updateAndGet { current ->
                    if (current.sessionId != observerSession) {
                        current
                    } else {
                        current.copy(
                            dialog =
                                current.dialog.copy(
                                    connectionState = connectionState,
                                    pages = pages,
                                    activeRender = activeRender,
                                    lastRefusal = lastRefusal,
                                    lastPageClosed = lastPageClosed,
                                ),
                        )
                    }
                }
            maybeAutoAttach(observerSession, updated, connectionState, pages)
        }
    }

    private fun maybeAutoAttach(
        observerSession: Long,
        state: ControllerState,
        connectionState: LichWebUiConnectionState,
        pages: List<WebUiPageDescriptor>,
    ) {
        if (state.sessionId != observerSession) return
        if (!state.handshakeReady) return
        if (!state.dialog.isOpen) return
        if (connectionState !is LichWebUiConnectionState.Connected) return
        if (pages.isEmpty()) return
        val address = pages.first().address
        val prev =
            controllerState.getAndUpdate { current ->
                if (current.sessionId != observerSession || !current.handshakeReady || !current.dialog.isOpen) {
                    current
                } else {
                    val selected = current.dialog.selectedPageAddress
                    if (selected != null && pages.any { it.address == selected }) {
                        current
                    } else {
                        current.copy(dialog = current.dialog.copy(selectedPageAddress = address))
                    }
                }
            }
        val committed =
            prev.sessionId == observerSession &&
                prev.handshakeReady &&
                prev.dialog.isOpen &&
                (prev.dialog.selectedPageAddress == null || pages.none { it.address == prev.dialog.selectedPageAddress })
        if (committed) {
            launchPageSwitch(observerSession, address)
        }
    }
}
