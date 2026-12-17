package warlockfe.warlock3.compose.ui.webui

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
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

    private var observerJob: Job? = null
    private var lastDetached: Pair<String, Int>? = null

    fun open(url: String) {
        _state.update {
            it.copy(
                isOpen = true,
                url = url,
                selectedPageAddress = null,
            )
        }
        lastDetached = null
        observerJob?.cancel()
        observerJob = scope.launch { observeClient() }
        scope.launch { client.connect(scope, url) }
    }

    fun selectPage(address: String) {
        if (_state.value.selectedPageAddress == address) {
            return
        }
        _state.update { it.copy(selectedPageAddress = address) }
        if (client.connectionState.value !is LichWebUiConnectionState.Connected) {
            return
        }
        scope.launch {
            try {
                val render = client.activeRender.value
                if (render != null && render.page != address) {
                    val key = render.page to render.generation
                    if (lastDetached != key) {
                        lastDetached = key
                        client.detach(render.page, render.generation)
                    }
                }
                client.attach(address)
            } catch (e: CancellationException) {
                throw e
            } catch (_: IllegalStateException) {
                // The transport disconnected while switching pages.
            }
        }
    }

    fun dispatchEvent(
        cid: String,
        event: String,
        payload: JsonElement? = null,
    ) {
        val render = client.activeRender.value ?: return
        scope.launch {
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
        _state.update {
            it.copy(
                isOpen = false,
                selectedPageAddress = null,
            )
        }
        lastDetached = null
        observerJob?.cancel()
        observerJob = null
        scope.launch {
            try {
                client.disconnect()
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                // Teardown already ran; nothing else to clean up.
            }
            _state.update { current ->
                if (current.isOpen) {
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

    private data class ClientSnapshot(
        val connectionState: LichWebUiConnectionState,
        val pages: List<WebUiPageDescriptor>,
        val activeRender: WebUiServerMessage.Render?,
        val lastRefusal: WebUiServerMessage.Refusal?,
        val lastPageClosed: WebUiServerMessage.PageClosed?,
    )

    private suspend fun observeClient() {
        combine(
            client.connectionState,
            client.pages,
            client.activeRender,
            client.lastRefusal,
            client.lastPageClosed,
        ) { connectionState, pages, activeRender, lastRefusal, lastPageClosed ->
            ClientSnapshot(connectionState, pages, activeRender, lastRefusal, lastPageClosed)
        }.collect { snapshot ->
            _state.update { current ->
                current.copy(
                    connectionState = snapshot.connectionState,
                    pages = snapshot.pages,
                    activeRender = snapshot.activeRender,
                    lastRefusal = snapshot.lastRefusal,
                    lastPageClosed = snapshot.lastPageClosed,
                )
            }
            maybeAutoAttach()
        }
    }

    private fun maybeAutoAttach() {
        val current = _state.value
        if (!current.isOpen) return
        if (current.connectionState !is LichWebUiConnectionState.Connected) return
        val pages = current.pages
        if (pages.isEmpty()) return
        val selected = current.selectedPageAddress
        if (selected != null && pages.any { it.address == selected }) return
        selectPage(pages.first().address)
    }
}
