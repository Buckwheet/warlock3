package warlockfe.warlock3.core.webui

import io.ktor.websocket.Frame
import io.ktor.websocket.WebSocketExtension
import io.ktor.websocket.WebSocketSession
import io.ktor.websocket.readText
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.ReceiveChannel
import kotlinx.coroutines.channels.SendChannel
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlin.coroutines.CoroutineContext
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

class KtorLichWebUiTransportTest {
    private class FakeWebSocketSession(
        private val outgoingOverride: SendChannel<Frame>? = null,
    ) : WebSocketSession {
        val incomingChannel = Channel<Frame>(Channel.UNLIMITED)
        val outgoingChannel = Channel<Frame>(Channel.UNLIMITED)
        val job = Job()

        override val coroutineContext: CoroutineContext
            get() = job

        override var masking: Boolean = false
        override var maxFrameSize: Long = Long.MAX_VALUE
        override val extensions: List<WebSocketExtension<*>> = emptyList()
        override val incoming: ReceiveChannel<Frame>
            get() = incomingChannel
        override val outgoing: SendChannel<Frame>
            get() = outgoingOverride ?: outgoingChannel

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

            val frame = session.outgoingChannel.tryReceive().getOrThrow()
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

            val frame = session.outgoingChannel.tryReceive().getOrThrow()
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

    @Test
    fun closeSurvivesCancellationWhileCloseFrameIsSuspended() =
        runBlocking {
            val sendStarted = CompletableDeferred<Unit>()
            val gate = CompletableDeferred<Unit>()
            val stored = Channel<Frame>(Channel.UNLIMITED)
            val outgoing =
                object : SendChannel<Frame> by stored {
                    override suspend fun send(element: Frame) {
                        sendStarted.complete(Unit)
                        gate.await()
                        stored.send(element)
                    }
                }
            val session = FakeWebSocketSession(outgoingOverride = outgoing)
            val transport = KtorLichWebUiTransport(session)

            val closeJob =
                launch {
                    transport.close()
                }
            withTimeout(5_000) { sendStarted.await() }
            closeJob.cancel()
            gate.complete(Unit)

            val frame = withTimeout(5_000) { stored.receive() }
            assertIs<Frame.Close>(frame)
            closeJob.join()
            transport.close()
            assertTrue(stored.tryReceive().isFailure)
        }

    @Test
    fun closeTimesOutBlockedSendAndCancelsSessionAndRequest() =
        runBlocking {
            val sendStarted = CompletableDeferred<Unit>()
            val sendReleased = CompletableDeferred<Unit>()
            val sendGate = CompletableDeferred<Unit>()
            val stored = Channel<Frame>(Channel.UNLIMITED)
            val outgoing =
                object : SendChannel<Frame> by stored {
                    override suspend fun send(element: Frame) {
                        sendStarted.complete(Unit)
                        try {
                            sendGate.await()
                        } finally {
                            sendReleased.complete(Unit)
                        }
                    }
                }
            val session = FakeWebSocketSession(outgoingOverride = outgoing)
            val requestJob = Job()
            val transport =
                KtorLichWebUiTransport(
                    session = session,
                    requestContext = requestJob,
                    closeTimeoutMillis = 100,
                )

            val closeJob = launch { transport.close() }
            try {
                withTimeout(5_000) { sendStarted.await() }
                withTimeout(5_000) { closeJob.join() }

                assertTrue(sendReleased.isCompleted)
                assertTrue(requestJob.isCancelled)
                assertTrue(session.job.isCancelled)
                transport.close()
                assertTrue(stored.tryReceive().isFailure)
            } finally {
                sendGate.complete(Unit)
            }
        }
}
