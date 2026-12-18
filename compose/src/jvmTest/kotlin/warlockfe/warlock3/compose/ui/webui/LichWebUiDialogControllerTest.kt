package warlockfe.warlock3.compose.ui.webui

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import warlockfe.warlock3.core.webui.LichWebUiClient
import warlockfe.warlock3.core.webui.LichWebUiConnectionState
import warlockfe.warlock3.core.webui.LichWebUiTransport
import java.util.ArrayDeque
import kotlin.coroutines.CoroutineContext
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class LichWebUiDialogControllerTest {
    private class FakeTransport : LichWebUiTransport {
        private val frames = Channel<String>(Channel.UNLIMITED)
        override val incoming: Flow<String> = frames.receiveAsFlow()
        private val _sent = MutableStateFlow<List<String>>(emptyList())
        val sent: StateFlow<List<String>> = _sent.asStateFlow()
        private val _closed = MutableStateFlow(false)
        val closed: StateFlow<Boolean> = _closed.asStateFlow()
        val closeStarted = CompletableDeferred<Unit>()
        var closeGate: CompletableDeferred<Unit>? = null
        var holdSendType: String? = null
        var sendGate: CompletableDeferred<Unit>? = null
        val sendReached = CompletableDeferred<String>()

        override suspend fun send(text: String) {
            val type =
                Json
                    .parseToJsonElement(text)
                    .jsonObject["type"]
                    ?.jsonPrimitive
                    ?.content
            if (holdSendType != null && type == holdSendType) {
                sendReached.complete(text)
                sendGate?.await()
            }
            _sent.update { it + text }
        }

        override suspend fun close() {
            closeStarted.complete(Unit)
            closeGate?.await()
            _closed.value = true
        }

        fun emit(text: String) {
            check(frames.trySend(text).isSuccess)
        }

        suspend fun awaitSentCount(count: Int) {
            withTimeout(5_000) { sent.first { it.size >= count } }
        }

        suspend fun awaitClosed() {
            withTimeout(5_000) { closed.first { it } }
        }
    }

    private fun FakeTransport.decoded(): List<JsonObject> = sent.value.map { Json.parseToJsonElement(it).jsonObject }

    private class QueuedDispatcher : CoroutineDispatcher() {
        private val queue = ArrayDeque<Runnable>()

        override fun dispatch(
            context: CoroutineContext,
            block: Runnable,
        ) {
            queue.addLast(block)
        }

        fun runNext(): Boolean {
            val next = queue.pollFirst() ?: return false
            next.run()
            return true
        }

        fun runUntil(predicate: () -> Boolean) {
            var steps = 0
            while (!predicate()) {
                check(runNext()) { "Dispatcher drained before condition was met" }
                check(++steps < MAX_STEPS) { "Condition was not met within $MAX_STEPS steps" }
            }
        }

        fun drain() {
            var steps = 0
            while (runNext()) {
                check(++steps < MAX_STEPS) { "Dispatcher did not drain within $MAX_STEPS steps" }
            }
        }

        private companion object {
            const val MAX_STEPS = 10_000
        }
    }

    private suspend fun LichWebUiDialogController.awaitState(predicate: (LichWebUiDialogState) -> Boolean): LichWebUiDialogState =
        withTimeout(5_000) { state.first(predicate) }

    @Test
    fun `open connects and auto-attaches to first page`() =
        runBlocking {
            val fake = FakeTransport()
            val client = LichWebUiClient { fake }
            val controller = LichWebUiDialogController(client, this)

            controller.open("ws://example")
            assertTrue(controller.state.value.isOpen)
            assertEquals("ws://example", controller.state.value.url)

            fake.emit(helloJson(pages = listOf("/a", "/b")))
            fake.awaitSentCount(1)
            controller.awaitState {
                it.connectionState is LichWebUiConnectionState.Connected &&
                    it.pages.map { page -> page.address } == listOf("/a", "/b") &&
                    it.selectedPageAddress == "/a"
            }

            val attach = fake.decoded().single()
            assertEquals("attach", attach.string("type"))
            assertEquals("/a", attach.string("page"))

            controller.close()
            fake.awaitClosed()
            controller.awaitState { it.connectionState is LichWebUiConnectionState.Disconnected }
            Unit
        }

    @Test
    fun `selectPage detaches previous render before attaching new page`() =
        runBlocking {
            val fake = FakeTransport()
            val client = LichWebUiClient { fake }
            val controller = LichWebUiDialogController(client, this)

            controller.open("ws://example")
            fake.emit(helloJson(pages = listOf("/a", "/b")))
            fake.awaitSentCount(1)
            fake.emit("""{"type":"render","page":"/a","generation":7,"tree":{"type":"text"}}""")
            withTimeout(5_000) { client.activeRender.first { it?.page == "/a" } }

            controller.selectPage("/b")
            fake.awaitSentCount(3)

            val frames = fake.decoded()
            assertEquals("attach", frames[0].string("type"))
            assertEquals("/a", frames[0].string("page"))
            assertEquals("detach", frames[1].string("type"))
            assertEquals("/a", frames[1].string("page"))
            assertEquals("7", frames[1].string("generation"))
            assertEquals("attach", frames[2].string("type"))
            assertEquals("/b", frames[2].string("page"))

            controller.close()
            fake.awaitClosed()
        }

    @Test
    fun `selectPage does not double detach the same render before a new render arrives`() =
        runBlocking {
            val fake = FakeTransport()
            val client = LichWebUiClient { fake }
            val controller = LichWebUiDialogController(client, this)

            controller.open("ws://example")
            fake.emit(helloJson(pages = listOf("/a", "/b", "/c")))
            fake.awaitSentCount(1)
            fake.emit("""{"type":"render","page":"/a","generation":4,"tree":{"type":"text"}}""")
            withTimeout(5_000) { client.activeRender.first { it?.page == "/a" } }

            controller.selectPage("/b")
            fake.awaitSentCount(3)
            controller.selectPage("/c")
            fake.awaitSentCount(4)

            val frames = fake.decoded()
            assertEquals("detach", frames[1].string("type"))
            assertEquals("/a", frames[1].string("page"))
            assertEquals("attach", frames[2].string("type"))
            assertEquals("/b", frames[2].string("page"))
            assertEquals("attach", frames[3].string("type"))
            assertEquals("/c", frames[3].string("page"))

            controller.close()
            fake.awaitClosed()
        }

    @Test
    fun `dispatchEvent sends event with active render page and generation`() =
        runBlocking {
            val fake = FakeTransport()
            val client = LichWebUiClient { fake }
            val controller = LichWebUiDialogController(client, this)

            controller.open("ws://example")
            fake.emit(helloJson(pages = listOf("/a")))
            fake.awaitSentCount(1)
            fake.emit("""{"type":"render","page":"/a","generation":3,"tree":{"type":"text"}}""")
            withTimeout(5_000) { client.activeRender.first { it?.page == "/a" } }

            controller.dispatchEvent("cid-1", "click", null)
            fake.awaitSentCount(2)

            val event = fake.decoded()[1]
            assertEquals("event", event.string("type"))
            assertEquals("/a", event.string("page"))
            assertEquals("cid-1", event.string("cid"))
            assertEquals("click", event.string("event"))
            assertEquals("3", event.string("generation"))
            assertFalse("payload" in event)

            controller.close()
            fake.awaitClosed()
        }

    @Test
    fun `dispatchEvent without active render sends no frame`() =
        runBlocking {
            val fake = FakeTransport()
            val client = LichWebUiClient { fake }
            val dispatcher = QueuedDispatcher()
            val controllerScope = CoroutineScope(SupervisorJob() + dispatcher)
            val controller = LichWebUiDialogController(client, controllerScope)

            controller.open("ws://example")
            fake.emit(helloJson(pages = listOf("/a")))
            dispatcher.runUntil { fake.sent.value.size == 1 && controller.state.value.selectedPageAddress == "/a" }
            dispatcher.drain()
            assertNull(controller.state.value.activeRender)

            controller.dispatchEvent("cid-1", "click", null)
            dispatcher.drain()
            assertEquals(1, fake.decoded().size)
            assertEquals("attach", fake.decoded().single().string("type"))

            controller.close()
            dispatcher.drain()
            controllerScope.cancel()
        }

    @Test
    fun `auto-attach does not send attach while closed`() =
        runBlocking {
            val first = FakeTransport()
            val second = FakeTransport()
            val transports = mutableListOf(first, second)
            val client = LichWebUiClient { transports.removeAt(0) }
            val dispatcher = QueuedDispatcher()
            val controllerScope = CoroutineScope(SupervisorJob() + dispatcher)
            val controller = LichWebUiDialogController(client, controllerScope)

            controller.open("ws://example")
            first.emit(helloJson(pages = emptyList()))
            dispatcher.runUntil {
                controller.state.value.connectionState is LichWebUiConnectionState.Connected &&
                    controller.state.value.pages
                        .isEmpty()
            }
            dispatcher.drain()

            controller.close()
            dispatcher.drain()
            assertTrue(first.closed.value)

            client.connect(controllerScope, "ws://example-2")
            second.emit(helloJson(pages = listOf("/a")))
            dispatcher.runUntil { client.pages.value.map { it.address } == listOf("/a") }
            dispatcher.drain()

            assertFalse(controller.state.value.isOpen)
            assertNull(controller.state.value.selectedPageAddress)
            assertTrue(second.sent.value.isEmpty())

            controllerScope.launch { client.disconnect() }
            dispatcher.drain()
            controllerScope.cancel()
        }

    @Test
    fun `auto-attach does not send attach when pages are empty`() =
        runBlocking {
            val fake = FakeTransport()
            val client = LichWebUiClient { fake }
            val dispatcher = QueuedDispatcher()
            val controllerScope = CoroutineScope(SupervisorJob() + dispatcher)
            val controller = LichWebUiDialogController(client, controllerScope)

            controller.open("ws://example")
            fake.emit(helloJson(pages = emptyList()))
            dispatcher.runUntil {
                controller.state.value.connectionState is LichWebUiConnectionState.Connected &&
                    controller.state.value.pages
                        .isEmpty()
            }
            dispatcher.drain()
            assertNull(controller.state.value.selectedPageAddress)
            assertTrue(fake.sent.value.isEmpty())

            controller.close()
            dispatcher.drain()
            assertTrue(fake.sent.value.isEmpty())
            controllerScope.cancel()
        }

    @Test
    fun `auto-attach does not reattach while selected page is still present`() =
        runBlocking {
            val fake = FakeTransport()
            val client = LichWebUiClient { fake }
            val dispatcher = QueuedDispatcher()
            val controllerScope = CoroutineScope(SupervisorJob() + dispatcher)
            val controller = LichWebUiDialogController(client, controllerScope)

            controller.open("ws://example")
            fake.emit(helloJson(pages = listOf("/a", "/b")))
            dispatcher.runUntil { fake.sent.value.size == 1 && controller.state.value.selectedPageAddress == "/a" }
            controller.selectPage("/b")
            dispatcher.runUntil { fake.sent.value.size == 2 && controller.state.value.selectedPageAddress == "/b" }

            fake.emit(
                """{"type":"pages","pages":[{"address":"/a","title":"A2"},{"address":"/b","title":"B2"}]}""",
            )
            dispatcher.runUntil {
                controller.state.value.pages
                    .map { page -> page.title } == listOf("A2", "B2")
            }
            dispatcher.drain()
            assertTrue(controller.state.value.isOpen)
            assertEquals("/b", controller.state.value.selectedPageAddress)

            controller.close()
            dispatcher.drain()
            val frames = fake.decoded()
            assertEquals(2, frames.size)
            assertEquals("attach", frames[0].string("type"))
            assertEquals("/a", frames[0].string("page"))
            assertEquals("attach", frames[1].string("type"))
            assertEquals("/b", frames[1].string("page"))
            controllerScope.cancel()
        }

    @Test
    fun `selectPage with already selected address sends no frame`() =
        runBlocking {
            val fake = FakeTransport()
            val client = LichWebUiClient { fake }
            val dispatcher = QueuedDispatcher()
            val controllerScope = CoroutineScope(SupervisorJob() + dispatcher)
            val controller = LichWebUiDialogController(client, controllerScope)

            controller.open("ws://example")
            fake.emit(helloJson(pages = listOf("/a", "/b")))
            dispatcher.runUntil { fake.sent.value.size == 1 && controller.state.value.selectedPageAddress == "/a" }
            dispatcher.drain()

            controller.selectPage("/a")
            dispatcher.drain()
            assertEquals(1, fake.decoded().size)

            controller.selectPage("/b")
            dispatcher.runUntil { fake.sent.value.size == 2 && controller.state.value.selectedPageAddress == "/b" }
            dispatcher.drain()

            val frames = fake.decoded()
            assertEquals(2, frames.size)
            assertEquals("attach", frames[1].string("type"))
            assertEquals("/b", frames[1].string("page"))

            controller.close()
            dispatcher.drain()
            controllerScope.cancel()
        }

    @Test
    fun `rapid page switches serialize detach and attach`() =
        runBlocking {
            val fake = FakeTransport()
            fake.holdSendType = "detach"
            val detachGate = CompletableDeferred<Unit>()
            fake.sendGate = detachGate
            val client = LichWebUiClient { fake }
            val controller = LichWebUiDialogController(client, this)

            controller.open("ws://example")
            fake.emit(helloJson(pages = listOf("/a", "/b", "/c")))
            fake.awaitSentCount(1)
            fake.emit("""{"type":"render","page":"/a","generation":7,"tree":{"type":"text"}}""")
            withTimeout(5_000) { client.activeRender.first { it?.page == "/a" } }

            controller.selectPage("/b")
            withTimeout(5_000) { fake.sendReached.await() }
            controller.selectPage("/c")
            repeat(20) { yield() }
            assertEquals("/c", controller.state.value.selectedPageAddress)
            assertEquals(1, fake.sent.value.size)

            detachGate.complete(Unit)
            fake.awaitSentCount(3)

            val frames = fake.decoded()
            assertEquals("attach", frames[0].string("type"))
            assertEquals("/a", frames[0].string("page"))
            assertEquals("detach", frames[1].string("type"))
            assertEquals("/a", frames[1].string("page"))
            assertEquals("7", frames[1].string("generation"))
            assertEquals("attach", frames[2].string("type"))
            assertEquals("/c", frames[2].string("page"))
            assertEquals("/c", controller.state.value.selectedPageAddress)

            controller.close()
            fake.awaitClosed()
        }

    @Test
    fun `reopen does not select old page before replacement handshake arrives`() =
        runBlocking {
            val first = FakeTransport()
            val second = FakeTransport()
            val transports = mutableListOf(first, second)
            val client = LichWebUiClient { transports.removeAt(0) }
            val controller = LichWebUiDialogController(client, this)

            controller.open("ws://first")
            first.emit(helloJson(pages = listOf("/a", "/b")))
            first.awaitSentCount(1)
            controller.awaitState {
                it.connectionState is LichWebUiConnectionState.Connected &&
                    it.selectedPageAddress == "/a"
            }

            controller.open("ws://second")
            withTimeout(5_000) { client.connectionState.first { it is LichWebUiConnectionState.Connecting } }
            repeat(50) { yield() }
            assertNull(controller.state.value.selectedPageAddress)
            assertTrue(second.sent.value.isEmpty())

            second.emit(helloJson(pages = listOf("/a")))
            second.awaitSentCount(1)
            controller.awaitState {
                it.connectionState is LichWebUiConnectionState.Connected &&
                    it.selectedPageAddress == "/a"
            }
            val attach = second.decoded().single()
            assertEquals("attach", attach.string("type"))
            assertEquals("/a", attach.string("page"))

            controller.close()
            second.awaitClosed()
            Unit
        }

    @Test
    fun `close disconnects and clears selected page`() =
        runBlocking {
            val fake = FakeTransport()
            val client = LichWebUiClient { fake }
            val controller = LichWebUiDialogController(client, this)

            controller.open("ws://example")
            fake.emit(helloJson(pages = listOf("/a")))
            fake.awaitSentCount(1)
            controller.awaitState {
                it.connectionState is LichWebUiConnectionState.Connected && it.selectedPageAddress == "/a"
            }

            controller.close()
            assertFalse(controller.state.value.isOpen)
            assertNull(controller.state.value.selectedPageAddress)
            fake.awaitClosed()
            controller.awaitState { it.connectionState is LichWebUiConnectionState.Disconnected }
            withTimeout(5_000) { client.connectionState.first { it is LichWebUiConnectionState.Disconnected } }
            Unit
        }

    @Test
    fun `open clears a previous selection`() =
        runBlocking {
            val fake = FakeTransport()
            val client = LichWebUiClient { fake }
            val controller = LichWebUiDialogController(client, this)

            controller.open("ws://example")
            fake.emit(helloJson(pages = listOf("/a")))
            fake.awaitSentCount(1)
            assertEquals("/a", controller.state.value.selectedPageAddress)

            controller.open("ws://example-2")
            assertNull(controller.state.value.selectedPageAddress)
            assertEquals("ws://example-2", controller.state.value.url)

            controller.close()
            fake.awaitClosed()
        }

    @Test
    fun `close disconnects installed transport after caller scope is cancelled`() =
        runBlocking {
            val fake = FakeTransport()
            val client = LichWebUiClient { fake }
            val controllerScope = CoroutineScope(Dispatchers.Default + Job())
            val controller = LichWebUiDialogController(client, controllerScope)

            controller.open("ws://example")
            fake.emit(helloJson(pages = listOf("/a")))
            fake.awaitSentCount(1)
            controllerScope.cancel()

            controller.close()
            assertFalse(controller.state.value.isOpen)
            assertNull(controller.state.value.selectedPageAddress)
            fake.awaitClosed()
            controller.awaitState { it.connectionState is LichWebUiConnectionState.Disconnected }
            withTimeout(5_000) { client.connectionState.first { it is LichWebUiConnectionState.Disconnected } }
            Unit
        }

    @Test
    fun `close cancels a pending connect attempt`() =
        runBlocking {
            val fake = FakeTransport()
            val openEntered = CompletableDeferred<Unit>()
            val openGate = CompletableDeferred<Unit>()
            val connectCancelled = CompletableDeferred<Unit>()
            val client =
                LichWebUiClient {
                    openEntered.complete(Unit)
                    try {
                        openGate.await()
                        fake
                    } catch (e: CancellationException) {
                        connectCancelled.complete(Unit)
                        throw e
                    }
                }
            val controllerScope = CoroutineScope(Dispatchers.Default + Job())
            val controller = LichWebUiDialogController(client, controllerScope)

            controller.open("ws://example")
            withTimeout(5_000) { openEntered.await() }
            withTimeout(5_000) { client.connectionState.first { it is LichWebUiConnectionState.Connecting } }
            controller.close()
            controllerScope.cancel()
            withTimeout(5_000) { connectCancelled.await() }
            withTimeout(5_000) { client.connectionState.first { it is LichWebUiConnectionState.Disconnected } }
            controller.awaitState { it.connectionState is LichWebUiConnectionState.Disconnected }
            assertFalse(controller.state.value.isOpen)
            assertTrue(fake.sent.value.isEmpty())
        }

    @Test
    fun `reopen ignores previous connection until new handshake arrives`() =
        runBlocking {
            val first = FakeTransport()
            val second = FakeTransport()
            first.closeGate = CompletableDeferred()
            val transports = mutableListOf(first, second)
            val client = LichWebUiClient { transports.removeAt(0) }
            val controller = LichWebUiDialogController(client, this)

            controller.open("ws://first")
            first.emit(helloJson(pages = listOf("/a", "/b")))
            first.awaitSentCount(1)
            controller.awaitState {
                it.connectionState is LichWebUiConnectionState.Connected &&
                    it.selectedPageAddress == "/a"
            }
            assertEquals(1, first.decoded().size)
            assertEquals("attach", first.decoded().single().string("type"))
            assertEquals("/a", first.decoded().single().string("page"))

            controller.open("ws://second")
            withTimeout(5_000) { first.closeStarted.await() }
            repeat(10) { yield() }
            assertNull(controller.state.value.selectedPageAddress)
            assertEquals(1, first.decoded().size)
            assertTrue(second.sent.value.isEmpty())

            first.closeGate!!.complete(Unit)
            second.emit(helloJson(pages = listOf("/a", "/b")))
            second.awaitSentCount(1)
            controller.awaitState {
                it.connectionState is LichWebUiConnectionState.Connected &&
                    it.selectedPageAddress == "/a"
            }
            val secondFrame = second.decoded().single()
            assertEquals("attach", secondFrame.string("type"))
            assertEquals("/a", secondFrame.string("page"))
            assertEquals(1, first.decoded().size)

            controller.close()
            second.awaitClosed()
            first.awaitClosed()
            Unit
        }

    @Test
    fun `queued auto-attach is dropped when close happens before it runs`() =
        runBlocking {
            val fake = FakeTransport()
            val client = LichWebUiClient { fake }
            val dispatcher = QueuedDispatcher()
            val controllerScope = CoroutineScope(SupervisorJob() + dispatcher)
            val controller = LichWebUiDialogController(client, controllerScope)

            controller.open("ws://example")
            fake.emit(helloJson(pages = listOf("/a")))
            dispatcher.runUntil { controller.state.value.selectedPageAddress == "/a" }
            assertTrue(fake.sent.value.isEmpty())

            controller.close()
            dispatcher.drain()
            assertFalse(controller.state.value.isOpen)
            assertNull(controller.state.value.selectedPageAddress)
            assertTrue(fake.closed.value)
            assertTrue(fake.sent.value.isEmpty())
            assertTrue(client.connectionState.value is LichWebUiConnectionState.Disconnected)
            controllerScope.cancel()
        }

    @Test
    fun `reopen with empty page list on multithreaded scope does not attach stale page`() =
        runBlocking {
            repeat(20) { iteration ->
                val first = FakeTransport()
                val second = FakeTransport()
                val transports = mutableListOf(first, second)
                val client = LichWebUiClient { transports.removeAt(0) }
                val controllerScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
                val controller = LichWebUiDialogController(client, controllerScope)
                try {
                    controller.open("ws://first-$iteration")
                    first.emit(helloJson(pages = listOf("/a", "/b")))
                    first.awaitSentCount(1)
                    controller.awaitState {
                        it.connectionState is LichWebUiConnectionState.Connected &&
                            it.selectedPageAddress == "/a"
                    }

                    controller.open("ws://second-$iteration")
                    second.emit(helloJson(pages = emptyList()))
                    second.emit("""{"type":"refusal","reason":"probe-$iteration","message":"probe"}""")
                    controller.awaitState {
                        it.connectionState is LichWebUiConnectionState.Connected &&
                            it.pages.isEmpty() &&
                            it.lastRefusal?.reason == "probe-$iteration"
                    }

                    assertNull(controller.state.value.selectedPageAddress)
                    assertTrue(second.sent.value.isEmpty())

                    controller.close()
                    second.awaitClosed()
                    first.awaitClosed()
                    controller.awaitState { it.connectionState is LichWebUiConnectionState.Disconnected }
                } finally {
                    controllerScope.cancel()
                }
            }
        }

    @Test
    fun `close racing with auto-attach never restores selection on closed dialog`() =
        runBlocking {
            repeat(20) { iteration ->
                val fake = FakeTransport()
                val client = LichWebUiClient { fake }
                val controllerScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
                val controller = LichWebUiDialogController(client, controllerScope)
                try {
                    controller.open("ws://race-$iteration")
                    fake.emit(helloJson(pages = listOf("/a", "/b")))
                    withTimeout(5_000) {
                        client.connectionState.first { it is LichWebUiConnectionState.Connected }
                    }
                    controller.close()
                    fake.awaitClosed()
                    controller.awaitState { it.connectionState is LichWebUiConnectionState.Disconnected }
                    assertFalse(controller.state.value.isOpen)
                    assertNull(controller.state.value.selectedPageAddress)
                } finally {
                    controllerScope.cancel()
                }
            }
        }

    @Test
    fun `dispose closes controller and ignores subsequent open calls`() =
        runBlocking {
            val fake = FakeTransport()
            var openCalls = 0
            val client =
                LichWebUiClient {
                    openCalls++
                    fake
                }
            val controllerScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            val controller = LichWebUiDialogController(client, controllerScope)
            try {
                controller.open("ws://dispose-first")
                fake.emit(helloJson(pages = emptyList()))
                controller.awaitState { it.connectionState is LichWebUiConnectionState.Connected }
                assertEquals(1, openCalls)

                controller.dispose()
                fake.awaitClosed()
                controller.awaitState { it.connectionState is LichWebUiConnectionState.Disconnected }
                assertFalse(controller.state.value.isOpen)

                controller.open("ws://dispose-second")
                assertFalse(controller.state.value.isOpen)
                assertEquals(1, openCalls)
            } finally {
                controllerScope.cancel()
            }
        }

    private fun helloJson(pages: List<String>): String {
        val encoded =
            pages.joinToString(",") { address ->
                """{"address":"$address","title":"$address"}"""
            }
        return """{"type":"hello","contract_version":1,"viewer":"alice","pages":[$encoded]}"""
    }

    private fun JsonObject.string(key: String): String? = this[key]?.jsonPrimitive?.content
}
