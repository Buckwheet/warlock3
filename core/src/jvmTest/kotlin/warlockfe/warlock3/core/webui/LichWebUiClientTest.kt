package warlockfe.warlock3.core.webui

import kotlinx.coroutines.CancellableContinuation
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.onCompletion
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlin.coroutines.resume
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class LichWebUiClientTest {
    private class FakeTransport : LichWebUiTransport {
        private val frames = Channel<String>(Channel.UNLIMITED)
        val collectionEnded = CompletableDeferred<Unit>()
        override val incoming: Flow<String> =
            frames.receiveAsFlow().onCompletion { collectionEnded.complete(Unit) }
        val sent = mutableListOf<String>()
        var closed = false

        override suspend fun send(text: String) {
            sent += text
        }

        override suspend fun close() {
            closed = true
        }

        fun emit(text: String) {
            check(frames.trySend(text).isSuccess)
        }

        fun fail(error: Throwable) {
            frames.close(error)
        }

        fun shutDown() {
            frames.close()
        }
    }

    private class UnblocksOnCloseTransport : LichWebUiTransport {
        private val readStarted = CompletableDeferred<Unit>()
        private val closeCalled = CompletableDeferred<Unit>()
        val collectionEnded = CompletableDeferred<Unit>()

        @Volatile
        var closed = false
            private set

        override val incoming: Flow<String> =
            flow<String> {
                withContext(NonCancellable) {
                    readStarted.complete(Unit)
                    closeCalled.await()
                }
                delay(Long.MAX_VALUE)
            }.onCompletion {
                collectionEnded.complete(Unit)
            }

        override suspend fun send(text: String) = Unit

        override suspend fun close() {
            closed = true
            closeCalled.complete(Unit)
        }

        suspend fun awaitReading() {
            withTimeout(5_000) { readStarted.await() }
        }
    }

    private suspend fun LichWebUiClient.awaitConnectionState(predicate: (LichWebUiConnectionState) -> Boolean): LichWebUiConnectionState =
        withTimeout(5_000) { connectionState.first(predicate) }

    private suspend fun LichWebUiClient.awaitRender(predicate: (WebUiServerMessage.Render?) -> Boolean) =
        withTimeout(5_000) { activeRender.first(predicate) }

    private suspend fun LichWebUiClient.awaitPageClosed(predicate: (WebUiServerMessage.PageClosed?) -> Boolean) =
        withTimeout(5_000) { lastPageClosed.first(predicate) }

    private suspend fun LichWebUiClient.awaitRefusal(predicate: (WebUiServerMessage.Refusal?) -> Boolean) =
        withTimeout(5_000) { lastRefusal.first(predicate) }

    private suspend fun LichWebUiClient.awaitPages(predicate: (List<WebUiPageDescriptor>) -> Boolean) =
        withTimeout(5_000) { pages.first(predicate) }

    @Test
    fun helloSetsConnectedAndPages() =
        runBlocking {
            val fake = FakeTransport()
            val client = LichWebUiClient { fake }
            client.connect(this, "ws://example")
            fake.emit(
                """{"type":"hello","contract_version":2,"viewer":"alice",""" +
                    """"pages":[{"address":"/a","title":"A","id":"pa"}]}""",
            )
            client.awaitConnectionState { it is LichWebUiConnectionState.Connected }
            assertEquals(LichWebUiConnectionState.Connected("alice", 2), client.connectionState.value)
            assertEquals(listOf(WebUiPageDescriptor("/a", "A", "pa")), client.pages.value)
            client.disconnect()
        }

    @Test
    fun pagesMessageUpdatesPages() =
        runBlocking {
            val fake = FakeTransport()
            val client = LichWebUiClient { fake }
            client.connect(this, "ws://example")
            fake.emit("""{"type":"hello","contract_version":1,"viewer":"alice","pages":[{"address":"/a"}]}""")
            client.awaitPages { it == listOf(WebUiPageDescriptor("/a")) }
            fake.emit("""{"type":"pages","pages":[{"address":"/b","title":"B","id":"pb"},{"address":"/c"}]}""")
            client.awaitPages { it.size == 2 }
            assertEquals(listOf(WebUiPageDescriptor("/b", "B", "pb"), WebUiPageDescriptor("/c")), client.pages.value)
            client.disconnect()
        }

    @Test
    fun renderMessageUpdatesActiveRender() =
        runBlocking {
            val fake = FakeTransport()
            val client = LichWebUiClient { fake }
            client.connect(this, "ws://example")
            fake.emit(
                """{"type":"render","page":"p","generation":5,"tree":{"cid":"root","type":"box",""" +
                    """"props":{"label":"hi"}},"bindings":{"b":["v"]},"submissions":{"s":["n"]},"resume":"r"}""",
            )
            client.awaitRender { it != null }
            val expected =
                WebUiServerMessage.Render(
                    "p",
                    5,
                    WebUiNode("root", "box", mapOf("label" to JsonPrimitive("hi"))),
                    mapOf("b" to listOf("v")),
                    mapOf("s" to listOf("n")),
                    "r",
                )
            assertEquals(expected, client.activeRender.value)
            client.disconnect()
        }

    @Test
    fun pageClosedClearsMatchingActiveRender() =
        runBlocking {
            val fake = FakeTransport()
            val client = LichWebUiClient { fake }
            client.connect(this, "ws://example")
            fake.emit("""{"type":"render","page":"p","generation":1,"tree":{"type":"text"}}""")
            client.awaitRender { it?.page == "p" }
            fake.emit("""{"type":"page_closed","page":"p","reason":"navigated"}""")
            client.awaitPageClosed { it != null }
            assertEquals(WebUiServerMessage.PageClosed("p", "navigated"), client.lastPageClosed.value)
            assertNull(client.activeRender.value)
            client.disconnect()
        }

    @Test
    fun pageClosedForOtherPageLeavesActiveRenderIntact() =
        runBlocking {
            val fake = FakeTransport()
            val client = LichWebUiClient { fake }
            client.connect(this, "ws://example")
            fake.emit("""{"type":"render","page":"a","generation":1,"tree":{"type":"text"}}""")
            client.awaitRender { it?.page == "a" }
            fake.emit("""{"type":"page_closed","page":"b","reason":"navigated"}""")
            client.awaitPageClosed { it?.page == "b" }
            assertEquals(WebUiServerMessage.PageClosed("b", "navigated"), client.lastPageClosed.value)
            assertEquals("a", client.activeRender.value?.page)
            client.disconnect()
        }

    @Test
    fun refusalUpdatesLastRefusal() =
        runBlocking {
            val fake = FakeTransport()
            val client = LichWebUiClient { fake }
            client.connect(this, "ws://example")
            fake.emit(
                """{"type":"refusal","reason":"stale","message":"m","page":"p","cid":"c","event":"e","request":"r"}""",
            )
            client.awaitRefusal { it != null }
            assertEquals(WebUiServerMessage.Refusal("stale", "m", "p", "c", "e", "r"), client.lastRefusal.value)
            client.disconnect()
        }

    @Test
    fun malformedFramesDoNotBreakReceiveLoop() =
        runBlocking {
            val fake = FakeTransport()
            val client = LichWebUiClient { fake }
            client.connect(this, "ws://example")
            fake.emit("not json")
            fake.emit("""{"type":"unknown"}""")
            fake.emit("""{"type":"render","page":"p","generation":"x","tree":{"type":"b"}}""")
            fake.emit("""{"type":"hello","contract_version":1,"viewer":"bob"}""")
            client.awaitConnectionState { it is LichWebUiConnectionState.Connected }
            assertEquals(LichWebUiConnectionState.Connected("bob", 1), client.connectionState.value)
            client.disconnect()
        }

    @Test
    fun incomingFlowFailureSetsFailed() =
        runBlocking {
            val fake = FakeTransport()
            val client = LichWebUiClient { fake }
            client.connect(this, "ws://example")
            fake.fail(IllegalStateException("socket broke"))
            client.awaitConnectionState { it is LichWebUiConnectionState.Failed }
            assertEquals(LichWebUiConnectionState.Failed("socket broke"), client.connectionState.value)
            client.disconnect()
        }

    @Test
    fun connectFailureSetsFailed() =
        runBlocking {
            val client = LichWebUiClient { throw IllegalStateException("boom") }
            client.connect(this, "ws://example")
            assertEquals(LichWebUiConnectionState.Failed("boom"), client.connectionState.value)
        }

    @Test
    fun connectFailureWithoutMessageUsesDefault() =
        runBlocking {
            val client = LichWebUiClient { throw RuntimeException() }
            client.connect(this, "ws://example")
            assertEquals(LichWebUiConnectionState.Failed("Connection failed"), client.connectionState.value)
        }

    @Test
    fun attachDetachAndSendEventEncodeClientMessages() =
        runBlocking {
            val fake = FakeTransport()
            val client = LichWebUiClient { fake }
            client.connect(this, "ws://example")
            client.attach("p", 4)
            client.attach("q", version = 2, resume = "tok")
            client.detach("p", 9)
            client.sendEvent("p", "c", "click", 2)
            client.sendEvent(
                "p",
                "c",
                "submit",
                3,
                payload = JsonPrimitive("hi"),
                submission = mapOf("n" to JsonPrimitive("Ada")),
                request = "req",
            )

            val expected =
                listOf(
                    WebUiClientMessage.Attach("p", 4),
                    WebUiClientMessage.Attach("q", 2, "tok"),
                    WebUiClientMessage.Detach("p", 9),
                    WebUiClientMessage.Event("p", "c", "click", 2),
                    WebUiClientMessage.Event(
                        "p",
                        "c",
                        "submit",
                        3,
                        JsonPrimitive("hi"),
                        mapOf("n" to JsonPrimitive("Ada")),
                        "req",
                    ),
                ).map(LichWebUiCodec::encodeClientMessage)
            assertEquals(expected, fake.sent)

            val first = Json.parseToJsonElement(fake.sent[0]).jsonObject
            assertEquals("attach", first["type"]?.jsonPrimitive?.content)
            assertEquals("p", first["page"]?.jsonPrimitive?.content)
            assertEquals(4, first["version"]?.jsonPrimitive?.int)

            val event = Json.parseToJsonElement(fake.sent[4]).jsonObject
            assertEquals("event", event["type"]?.jsonPrimitive?.content)
            assertEquals("submit", event["event"]?.jsonPrimitive?.content)
            assertEquals("hi", event["payload"]?.jsonPrimitive?.content)
            assertEquals("req", event["request"]?.jsonPrimitive?.content)
            assertEquals(Json.parseToJsonElement("""{"n":"Ada"}"""), event["submission"])
            client.disconnect()
        }

    @Test
    fun disconnectResetsStateAndClosesTransport() =
        runBlocking {
            val fake = FakeTransport()
            val client = LichWebUiClient { fake }
            val scope = CoroutineScope(Job() + Dispatchers.Default)
            try {
                client.connect(scope, "ws://example")
                fake.emit("""{"type":"hello","contract_version":1,"viewer":"alice"}""")
                client.awaitConnectionState { it is LichWebUiConnectionState.Connected }
                fake.emit("""{"type":"render","page":"p","generation":1,"tree":{"type":"text"}}""")
                client.awaitRender { it != null }
                client.disconnect()
                withTimeout(5_000) { fake.collectionEnded.await() }
                assertTrue(fake.closed)
                assertEquals(LichWebUiConnectionState.Disconnected, client.connectionState.value)
                assertNull(client.activeRender.value)
            } finally {
                scope.cancel()
                fake.shutDown()
            }
        }

    @Test
    fun disconnectWhileOpeningClosesLateTransportAndSuppressesState() =
        runBlocking {
            val openStarted = CompletableDeferred<Unit>()
            val releaseOpen = CompletableDeferred<Unit>()
            val late = FakeTransport()
            val client =
                LichWebUiClient {
                    openStarted.complete(Unit)
                    releaseOpen.await()
                    late
                }
            val scope = CoroutineScope(Job() + Dispatchers.Default)
            try {
                val connectJob = scope.launch { client.connect(scope, "ws://example") }
                withTimeout(5_000) { openStarted.await() }
                client.disconnect()
                releaseOpen.complete(Unit)
                withTimeout(5_000) { connectJob.join() }
                assertTrue(late.closed)
                assertEquals(LichWebUiConnectionState.Disconnected, client.connectionState.value)
                late.emit("""{"type":"hello","contract_version":1,"viewer":"late"}""")
                assertEquals(LichWebUiConnectionState.Disconnected, client.connectionState.value)
            } finally {
                releaseOpen.complete(Unit)
                scope.cancel()
                late.shutDown()
            }
        }

    @Test
    fun disconnectFinishesClosingTransportAfterCallerCancellation() =
        runBlocking {
            val closeStarted = CompletableDeferred<Unit>()
            var closeContinuation: CancellableContinuation<Unit>? = null
            var closed = false
            val fake =
                object : LichWebUiTransport {
                    override val incoming: Flow<String> =
                        Channel<String>(Channel.UNLIMITED).receiveAsFlow()

                    override suspend fun send(text: String) = Unit

                    override suspend fun close() {
                        suspendCancellableCoroutine<Unit> { continuation ->
                            closeContinuation = continuation
                            closeStarted.complete(Unit)
                        }
                        closed = true
                    }
                }
            val client = LichWebUiClient { fake }
            val scope = CoroutineScope(Job() + Dispatchers.Default)
            val jobs = CoroutineScope(Job() + Dispatchers.Unconfined)
            try {
                client.connect(scope, "ws://example")
                val disconnectJob = jobs.launch { client.disconnect() }
                withTimeout(5_000) { closeStarted.await() }
                disconnectJob.cancel()
                yield()
                closeContinuation?.let { if (it.isActive) it.resume(Unit) }
                withTimeout(5_000) { disconnectJob.join() }
                assertTrue(closed)
                assertEquals(LichWebUiConnectionState.Disconnected, client.connectionState.value)
            } finally {
                closeContinuation?.let { if (it.isActive) it.resume(Unit) }
                jobs.cancel()
                scope.cancel()
            }
        }

    @Test
    fun cancelledConnectStillClosesDiscardedTransport() =
        runBlocking {
            val openStarted = CompletableDeferred<Unit>()
            val releaseOpen = CompletableDeferred<Unit>()
            val closeStarted = CompletableDeferred<Unit>()
            var closeContinuation: CancellableContinuation<Unit>? = null
            var closed = false
            val late =
                object : LichWebUiTransport {
                    override val incoming: Flow<String> =
                        Channel<String>(Channel.UNLIMITED).receiveAsFlow()

                    override suspend fun send(text: String) = Unit

                    override suspend fun close() {
                        suspendCancellableCoroutine<Unit> { continuation ->
                            closeContinuation = continuation
                            closeStarted.complete(Unit)
                        }
                        closed = true
                    }
                }
            val client =
                LichWebUiClient {
                    openStarted.complete(Unit)
                    releaseOpen.await()
                    late
                }
            val scope = CoroutineScope(Job() + Dispatchers.Default)
            val jobs = CoroutineScope(Job() + Dispatchers.Unconfined)
            try {
                val connectJob = jobs.launch { client.connect(scope, "ws://example") }
                withTimeout(5_000) { openStarted.await() }
                client.disconnect()
                releaseOpen.complete(Unit)
                withTimeout(5_000) { closeStarted.await() }
                connectJob.cancel()
                yield()
                closeContinuation?.let { if (it.isActive) it.resume(Unit) }
                withTimeout(5_000) { connectJob.join() }
                assertTrue(closed)
            } finally {
                releaseOpen.complete(Unit)
                closeContinuation?.let { if (it.isActive) it.resume(Unit) }
                jobs.cancel()
                scope.cancel()
            }
        }

    @Test
    fun staleDisconnectDoesNotOverwriteNewSession() =
        runBlocking {
            val first = FakeTransport()
            val second = FakeTransport()
            val firstCloseStarted = CompletableDeferred<Unit>()
            val releaseFirstClose = CompletableDeferred<Unit>()
            val gatedFirst =
                object : LichWebUiTransport {
                    override val incoming: Flow<String> = first.incoming

                    override suspend fun send(text: String) = first.send(text)

                    override suspend fun close() {
                        firstCloseStarted.complete(Unit)
                        releaseFirstClose.await()
                        first.close()
                    }
                }
            var opens = 0
            val client =
                LichWebUiClient {
                    opens++
                    if (opens == 1) gatedFirst else second
                }
            val scope = CoroutineScope(Job() + Dispatchers.Default)
            val jobs = CoroutineScope(Job() + Dispatchers.Default)
            try {
                client.connect(scope, "ws://example")
                first.emit("""{"type":"hello","contract_version":1,"viewer":"first"}""")
                client.awaitConnectionState { it == LichWebUiConnectionState.Connected("first", 1) }

                val disconnectJob = jobs.launch { client.disconnect() }
                withTimeout(5_000) { firstCloseStarted.await() }

                client.connect(scope, "ws://example")
                second.emit("""{"type":"hello","contract_version":1,"viewer":"second"}""")
                client.awaitConnectionState { it == LichWebUiConnectionState.Connected("second", 1) }
                second.emit("""{"type":"render","page":"p2","generation":1,"tree":{"type":"text"}}""")
                client.awaitRender { it?.page == "p2" }

                releaseFirstClose.complete(Unit)
                withTimeout(5_000) { disconnectJob.join() }
                assertEquals(LichWebUiConnectionState.Connected("second", 1), client.connectionState.value)
                assertEquals("p2", client.activeRender.value?.page)
                client.disconnect()
            } finally {
                releaseFirstClose.complete(Unit)
                jobs.cancel()
                scope.cancel()
                first.shutDown()
                second.shutDown()
            }
        }

    @Test
    fun overlappingConnectAfterDisconnectWithOnlyHelloClearsPreviousRender() =
        runBlocking {
            val first = FakeTransport()
            val second = FakeTransport()
            val firstCloseStarted = CompletableDeferred<Unit>()
            val releaseFirstClose = CompletableDeferred<Unit>()
            val gatedFirst =
                object : LichWebUiTransport {
                    override val incoming: Flow<String> = first.incoming

                    override suspend fun send(text: String) = first.send(text)

                    override suspend fun close() {
                        firstCloseStarted.complete(Unit)
                        releaseFirstClose.await()
                        first.close()
                    }
                }
            var opens = 0
            val client =
                LichWebUiClient {
                    opens++
                    if (opens == 1) gatedFirst else second
                }
            val scope = CoroutineScope(Job() + Dispatchers.Default)
            val jobs = CoroutineScope(Job() + Dispatchers.Default)
            try {
                client.connect(scope, "ws://example")
                first.emit("""{"type":"hello","contract_version":1,"viewer":"first"}""")
                client.awaitConnectionState { it == LichWebUiConnectionState.Connected("first", 1) }
                first.emit("""{"type":"render","page":"p1","generation":1,"tree":{"type":"text"}}""")
                client.awaitRender { it?.page == "p1" }

                val disconnectJob = jobs.launch { client.disconnect() }
                withTimeout(5_000) { firstCloseStarted.await() }

                client.connect(scope, "ws://example")
                second.emit("""{"type":"hello","contract_version":1,"viewer":"second"}""")
                client.awaitConnectionState { it == LichWebUiConnectionState.Connected("second", 1) }
                assertNull(client.activeRender.value)

                releaseFirstClose.complete(Unit)
                withTimeout(5_000) { disconnectJob.join() }
                assertEquals(LichWebUiConnectionState.Connected("second", 1), client.connectionState.value)
                assertNull(client.activeRender.value)
                client.disconnect()
            } finally {
                releaseFirstClose.complete(Unit)
                jobs.cancel()
                scope.cancel()
                first.shutDown()
                second.shutDown()
            }
        }

    @Test
    fun connectReplacementWithOnlyHelloClearsPreviousRender() =
        runBlocking {
            val first = FakeTransport()
            val second = FakeTransport()
            var opens = 0
            val client =
                LichWebUiClient {
                    opens++
                    if (opens == 1) first else second
                }
            val scope = CoroutineScope(Job() + Dispatchers.Default)
            try {
                client.connect(scope, "ws://first")
                first.emit("""{"type":"hello","contract_version":1,"viewer":"first"}""")
                client.awaitConnectionState { it == LichWebUiConnectionState.Connected("first", 1) }
                first.emit("""{"type":"render","page":"p1","generation":1,"tree":{"type":"text"}}""")
                client.awaitRender { it?.page == "p1" }

                client.connect(scope, "ws://second")
                second.emit("""{"type":"hello","contract_version":1,"viewer":"second"}""")
                client.awaitConnectionState { it == LichWebUiConnectionState.Connected("second", 1) }
                assertNull(client.activeRender.value)
                client.disconnect()
            } finally {
                scope.cancel()
                first.shutDown()
                second.shutDown()
            }
        }

    @Test
    fun disconnectUnblocksIncomingBeforeJoiningReceiveJob() =
        runBlocking {
            val fake = UnblocksOnCloseTransport()
            val client = LichWebUiClient { fake }
            val scope = CoroutineScope(Job() + Dispatchers.Default)
            try {
                client.connect(scope, "ws://example")
                fake.awaitReading()
                withTimeout(5_000) { client.disconnect() }
                assertTrue(fake.closed)
                assertTrue(fake.collectionEnded.isCompleted)
                assertEquals(LichWebUiConnectionState.Disconnected, client.connectionState.value)
            } finally {
                fake.close()
                scope.cancel()
            }
        }

    @Test
    fun connectReplacementUnblocksPreviousIncomingBeforeJoiningReceiveJob() =
        runBlocking {
            val first = UnblocksOnCloseTransport()
            val second = FakeTransport()
            var opens = 0
            val client =
                LichWebUiClient {
                    opens++
                    if (opens == 1) first else second
                }
            val scope = CoroutineScope(Job() + Dispatchers.Default)
            try {
                client.connect(scope, "ws://first")
                first.awaitReading()
                withTimeout(5_000) { client.connect(scope, "ws://second") }
                assertTrue(first.closed)
                assertTrue(first.collectionEnded.isCompleted)
                second.emit("""{"type":"hello","contract_version":1,"viewer":"second"}""")
                client.awaitConnectionState { it == LichWebUiConnectionState.Connected("second", 1) }
                client.disconnect()
            } finally {
                first.close()
                second.shutDown()
                scope.cancel()
            }
        }
}
