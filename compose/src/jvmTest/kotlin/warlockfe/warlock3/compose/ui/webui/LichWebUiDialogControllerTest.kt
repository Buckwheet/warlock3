package warlockfe.warlock3.compose.ui.webui

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import warlockfe.warlock3.core.webui.LichWebUiClient
import warlockfe.warlock3.core.webui.LichWebUiConnectionState
import warlockfe.warlock3.core.webui.LichWebUiTransport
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

        override suspend fun send(text: String) {
            _sent.update { it + text }
        }

        override suspend fun close() {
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
            val controller = LichWebUiDialogController(client, this)

            controller.open("ws://example")
            fake.emit(helloJson(pages = listOf("/a")))
            fake.awaitSentCount(1)
            assertNull(controller.state.value.activeRender)

            controller.dispatchEvent("cid-1", "click", null)

            controller.close()
            fake.awaitClosed()
            assertEquals(1, fake.decoded().size)
            assertEquals("attach", fake.decoded().single().string("type"))
        }

    @Test
    fun `auto-attach does not send attach while closed`() =
        runBlocking {
            val fake = FakeTransport()
            val client = LichWebUiClient { fake }
            val controller = LichWebUiDialogController(client, this)

            client.connect(this, "ws://example")
            fake.emit(helloJson(pages = listOf("/a")))
            withTimeout(5_000) {
                client.pages.first { pages -> pages.map { it.address } == listOf("/a") }
            }
            // Give the controller's observer a chance to act if it were running.
            controller.close()
            fake.awaitClosed()
            assertTrue(fake.sent.value.isEmpty())
        }

    @Test
    fun `auto-attach does not send attach when pages are empty`() =
        runBlocking {
            val fake = FakeTransport()
            val client = LichWebUiClient { fake }
            val controller = LichWebUiDialogController(client, this)

            controller.open("ws://example")
            fake.emit(helloJson(pages = emptyList()))
            controller.awaitState {
                it.connectionState is LichWebUiConnectionState.Connected && it.pages.isEmpty()
            }
            assertNull(controller.state.value.selectedPageAddress)

            controller.close()
            fake.awaitClosed()
            assertTrue(fake.sent.value.isEmpty())
        }

    @Test
    fun `auto-attach does not reattach while selected page is still present`() =
        runBlocking {
            val fake = FakeTransport()
            val client = LichWebUiClient { fake }
            val controller = LichWebUiDialogController(client, this)

            controller.open("ws://example")
            fake.emit(helloJson(pages = listOf("/a", "/b")))
            fake.awaitSentCount(1)
            controller.selectPage("/b")
            fake.awaitSentCount(2)

            fake.emit(
                """{"type":"pages","pages":[{"address":"/a","title":"A2"},{"address":"/b","title":"B2"}]}""",
            )
            controller.awaitState {
                it.pages.map { page -> page.title } == listOf("A2", "B2")
            }

            controller.close()
            fake.awaitClosed()
            val frames = fake.decoded()
            assertEquals(2, frames.size)
            assertEquals("attach", frames[0].string("type"))
            assertEquals("/a", frames[0].string("page"))
            assertEquals("attach", frames[1].string("type"))
            assertEquals("/b", frames[1].string("page"))
        }

    @Test
    fun `selectPage with already selected address sends no frame`() =
        runBlocking {
            val fake = FakeTransport()
            val client = LichWebUiClient { fake }
            val controller = LichWebUiDialogController(client, this)

            controller.open("ws://example")
            fake.emit(helloJson(pages = listOf("/a", "/b")))
            fake.awaitSentCount(1)
            assertEquals("/a", controller.state.value.selectedPageAddress)

            controller.selectPage("/a")
            controller.selectPage("/b")
            fake.awaitSentCount(2)

            val frames = fake.decoded()
            assertEquals(2, frames.size)
            assertEquals("attach", frames[1].string("type"))
            assertEquals("/b", frames[1].string("page"))

            controller.close()
            fake.awaitClosed()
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

    private fun helloJson(pages: List<String>): String {
        val encoded =
            pages.joinToString(",") { address ->
                """{"address":"$address","title":"$address"}"""
            }
        return """{"type":"hello","contract_version":1,"viewer":"alice","pages":[$encoded]}"""
    }

    private fun JsonObject.string(key: String): String? = this[key]?.jsonPrimitive?.content
}
