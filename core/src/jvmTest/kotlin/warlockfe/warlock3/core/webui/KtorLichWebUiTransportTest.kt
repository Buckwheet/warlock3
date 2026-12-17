package warlockfe.warlock3.core.webui

import io.ktor.client.HttpClient
import io.ktor.websocket.Frame
import io.ktor.websocket.WebSocketExtension
import io.ktor.websocket.WebSocketSession
import io.ktor.websocket.readText
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.ReceiveChannel
import kotlinx.coroutines.channels.SendChannel
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlin.coroutines.CoroutineContext
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

class KtorLichWebUiTransportTest {
    private class FakeWebSocketSession : WebSocketSession {
        val incomingChannel = Channel<Frame>(Channel.UNLIMITED)
        val outgoingChannel = Channel<Frame>(Channel.UNLIMITED)
        private val job = Job()

        override val coroutineContext: CoroutineContext
            get() = job

        override var masking: Boolean = false
        override var maxFrameSize: Long = Long.MAX_VALUE
        override val extensions: List<WebSocketExtension<*>> = emptyList()
        override val incoming: ReceiveChannel<Frame>
            get() = incomingChannel
        override val outgoing: SendChannel<Frame>
            get() = outgoingChannel

        override suspend fun flush() = Unit

        @Suppress("OVERRIDE_DEPRECATION")
        override fun terminate() {
            incomingChannel.cancel()
            outgoingChannel.cancel()
            job.cancel()
        }
    }

    @Test
    fun incomingEmitsDecodedTextFramesAndIgnoresNonTextFrames() =
        runBlocking {
            val session = FakeWebSocketSession()
            val transport = KtorLichWebUiTransport(session)
            session.incomingChannel.send(Frame.Text("first"))
            session.incomingChannel.send(Frame.Binary(fin = true, data = "not-a-text-frame".encodeToByteArray()))
            session.incomingChannel.send(Frame.Text("second"))
            session.incomingChannel.close()

            val received = transport.incoming.toList()

            assertEquals(listOf("first", "second"), received)
            assertTrue("not-a-text-frame" !in received)
        }

    @Test
    fun sendWritesTextFrameToOutgoing() =
        runBlocking {
            val session = FakeWebSocketSession()
            val transport = KtorLichWebUiTransport(session)

            transport.send("hello")

            val frame = session.outgoingChannel.receive()
            val textFrame = assertIs<Frame.Text>(frame)
            assertEquals("hello", textFrame.readText())
        }

    @Test
    fun closeIsIdempotent() =
        runBlocking {
            val session = FakeWebSocketSession()
            val transport = KtorLichWebUiTransport(session)

            transport.close()
            transport.close()

            val frame = session.outgoingChannel.receive()
            assertIs<Frame.Close>(frame)
            assertTrue(session.outgoingChannel.tryReceive().isFailure)
        }

    @Test
    fun closeSwallowsAlreadyClosedSessionErrors() =
        runBlocking {
            val session = FakeWebSocketSession()
            val transport = KtorLichWebUiTransport(session)
            session.outgoingChannel.close()

            transport.close()
            transport.close()
        }
}
