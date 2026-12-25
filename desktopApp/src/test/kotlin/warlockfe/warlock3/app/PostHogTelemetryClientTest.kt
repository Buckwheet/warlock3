package warlockfe.warlock3.app

import dev.nucleusframework.window.tao.TaoRenderBackend
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.io.ByteArrayInputStream
import java.io.File
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.nio.file.Files
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import java.util.zip.GZIPInputStream
import kotlin.concurrent.thread
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class PostHogTelemetryClientTest {
    private val on = TelemetryPreferences(interactionTiming = true)

    private fun withDir(block: (File) -> Unit) {
        val dir = Files.createTempDirectory("posthog-client-test").toFile()
        runCatching { block(dir) }.also { dir.deleteRecursively() }.getOrThrow()
    }

    private fun client(
        dir: File,
        prefs: TelemetryPreferences = TelemetryPreferences(),
        transport: suspend (String, ByteArray) -> Boolean = { _, _ -> true },
        appRelease: String = "1.2.3",
        host: String = POSTHOG_HOST,
        buffer: TelemetryBatchRingBuffer = TelemetryBatchRingBuffer(dir),
        scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO),
    ) = PostHogTelemetryClient(buffer, { prefs }, appRelease, host, POSTHOG_API_KEY, transport, scope)

    private fun payload(text: String) = Json.parseToJsonElement(text).jsonObject

    private fun JsonObject.events() = (getValue("batch") as JsonArray).map { it.jsonObject }

    private fun JsonObject.props() = events().first().getValue("properties").jsonObject

    private fun JsonObject.eventProps(index: Int) = events()[index].getValue("properties").jsonObject

    private fun eventNames(c: PostHogTelemetryClient) = payload(c.previewNextPayload()).events().map { it.pr("event").content }

    private fun JsonObject.pr(key: String) = getValue(key).jsonPrimitive

    private fun assertAnonymousBatch(events: List<JsonObject>) {
        assertTrue(events.isNotEmpty())
        val ids = events.map { it.pr("distinct_id").content }.toSet()
        assertEquals(1, ids.size)
        assertTrue(runCatching { UUID.fromString(ids.single()) }.isSuccess)
        events.forEach { assertEquals(JsonPrimitive(false), it.getValue("properties").jsonObject["\$process_person_profile"]) }
        events.forEach { assertEquals(JsonPrimitive(true), it.getValue("properties").jsonObject["\$geoip_disable"]) }
    }

    private fun withStalledPeer(
        sendHeaders: Boolean,
        block: suspend CoroutineScope.(port: Int, accepted: CountDownLatch, closed: CountDownLatch) -> Unit,
    ) = runBlocking {
        val accepted = CountDownLatch(1)
        val closed = CountDownLatch(1)
        val socketRef = AtomicReference<Socket?>(null)
        val server = ServerSocket(0)
        val peer =
            launch(Dispatchers.IO) {
                runCatching {
                    server.accept().use { socket ->
                        socketRef.set(socket)
                        accepted.countDown()
                        val input = socket.getInputStream()
                        if (sendHeaders) {
                            val tail = ArrayDeque<Int>(4)
                            while (true) {
                                val b = input.read()
                                if (b == -1) break
                                if (tail.size == 4) tail.removeFirst()
                                tail.addLast(b)
                                if (tail.toList() == listOf(13, 10, 13, 10)) break
                            }
                            socket.getOutputStream().write("HTTP/1.1 200 OK\r\nContent-Length: 10\r\n\r\n".toByteArray())
                            socket.getOutputStream().flush()
                        }
                        while (input.read() != -1) {}
                    }
                }.also { closed.countDown() }
            }
        try {
            block(server.localPort, accepted, closed)
        } finally {
            try {
                socketRef.get()?.close()
            } catch (_: Throwable) {
            }
            try {
                server.close()
            } catch (_: Throwable) {
            }
            try {
                withTimeout(5_000) { peer.join() }
            } catch (_: Throwable) {
            }
        }
    }

    @Test
    fun `ui stall and session health are dropped unless performance metrics is on`() =
        withDir { dir ->
            val offPrefs = AtomicReference(TelemetryPreferences(interactionTiming = true, systemProfile = true))
            val off = PostHogTelemetryClient(TelemetryBatchRingBuffer(File(dir, "off")), { offPrefs.get() }, "1.2.3")
            off.recordUiStall(300.0, true, false, listOf("com.example.Frame.tick"))
            off.recordSessionHealth(60.0, 16.0, 100, 256, 5, 1, 2)
            assertEquals(emptyList(), payload(off.previewNextPayload()).events())
            // Events recorded without consent must not appear in the queue after a later opt-in.
            offPrefs.set(TelemetryPreferences(performanceMetrics = true, systemProfile = true))
            assertEquals(emptyList(), payload(off.previewNextPayload()).events())

            val prefs = AtomicReference(TelemetryPreferences(performanceMetrics = true, systemProfile = true))
            val live = PostHogTelemetryClient(TelemetryBatchRingBuffer(File(dir, "live")), { prefs.get() }, "1.2.3")
            live.recordUiStall(300.0, true, false, listOf("com.example.Frame.tick"))
            live.recordSessionHealth(60.0, 16.0, 100, 256, 5, 1, 2)
            val profiled = payload(live.previewNextPayload()).events()
            assertEquals(listOf("ui_stall", "session_health"), profiled.map { it.pr("event").content })
            profiled.forEach { e ->
                val props = e.getValue("properties").jsonObject
                assertTrue(props.pr("os_name").content.isNotBlank() && props.pr("renderer").content.isNotBlank())
            }
            prefs.set(TelemetryPreferences(performanceMetrics = true))
            val stripped =
                profiled.map { e ->
                    JsonObject(e + ("properties" to JsonObject(e.getValue("properties").jsonObject - "os_name" - "renderer")))
                }
            assertEquals(stripped, payload(live.previewNextPayload()).events())
            prefs.set(TelemetryPreferences(systemProfile = true))
            assertEquals(emptyList(), payload(live.previewNextPayload()).events())
        }

    @Test
    fun `ui stall caps top frames at three and scrubs them`() =
        withDir { dir ->
            val prefs = AtomicReference(TelemetryPreferences(performanceMetrics = true))
            val c = PostHogTelemetryClient(TelemetryBatchRingBuffer(dir), { prefs.get() }, "1.2.3")
            val frames = listOf("C:\\Users\\alice\\Frame.kt", " -x", "com.example.Frame.tick", "com.example.Frame.extra")
            c.recordUiStall(350.0, true, null, frames)
            prefs.set(TelemetryPreferences(performanceMetrics = true, systemProfile = true))
            val event = payload(c.previewNextPayload()).events().single()
            assertAnonymousBatch(listOf(event))
            val props = event.getValue("properties").jsonObject
            assertEquals("ui_stall" to "1.2.3", event.pr("event").content to props.pr("app_release").content)
            assertEquals(JsonPrimitive(350.0) to JsonPrimitive(true), props["gap_ms"] to props["focused_before"])
            assertEquals(JsonNull, props["focused_after"])
            val expectedFrames = listOf(FILTERED_TEXT, FILTERED_TEXT, "com.example.Frame.tick")
            assertEquals(expectedFrames, (props.getValue("top_frames") as JsonArray).map { it.jsonPrimitive.content })
            assertFalse(props.containsKey("os_name") || props.containsKey("renderer"))
        }

    @Test
    fun `session health carries numeric fields and omits system profile when off`() =
        withDir { dir ->
            val prefs = AtomicReference(TelemetryPreferences(performanceMetrics = true))
            val c = PostHogTelemetryClient(TelemetryBatchRingBuffer(dir), { prefs.get() }, "9.9.9")
            c.recordSessionHealth(59.5, 16.7, 128, 512, 7, 2, 3)
            prefs.set(TelemetryPreferences(performanceMetrics = true, systemProfile = true))
            val event = payload(c.previewNextPayload()).events().single()
            assertAnonymousBatch(listOf(event))
            val props = event.getValue("properties").jsonObject
            assertEquals("session_health" to "9.9.9", event.pr("event").content to props.pr("app_release").content)
            assertEquals(JsonPrimitive(59.5) to JsonPrimitive(16.7), props["fps"] to props["frame_max_ms"])
            assertEquals(JsonPrimitive(128L) to JsonPrimitive(512L), props["heap_used_mb"] to props["heap_max_mb"])
            assertEquals(JsonPrimitive(7L), props["gc_delta_time_ms"])
            assertEquals(JsonPrimitive(2) to JsonPrimitive(3), props["window_count"] to props["tab_count"])
            assertFalse(props.containsKey("os_name") || props.containsKey("renderer"))
        }

    @Test
    fun `events are anonymous scrubbed and preference gated`() =
        withDir { dir ->
            val off = client(dir)
            off.recordInteraction("story_page_scroll", 1.0)
            assertEquals(emptyList(), payload(off.previewNextPayload()).events())
            val c = client(dir, on)
            c.recordInteraction("story_page_scroll", 12.5, 3)
            c.recordInteraction("group_hud_recompose", 2.0)
            val events = payload(c.previewNextPayload()).events()
            assertEquals(2, events.size)
            assertAnonymousBatch(events)
            val firstProps = events.first().getValue("properties").jsonObject
            assertFalse(firstProps.containsKey("os_name") || firstProps.containsKey("renderer"))
            assertTrue(c.previewNextPayload().contains("\n"))
            val profiled = client(dir, on.copy(systemProfile = true))
            profiled.recordInteraction("story_page_scroll", 2.0)
            val profileEvent = payload(profiled.previewNextPayload()).events().single()
            assertAnonymousBatch(listOf(profileEvent))
            val profileProps = profileEvent.getValue("properties").jsonObject
            assertTrue(profileProps.pr("os_name").content.isNotBlank())
            assertTrue(profileProps.pr("renderer").content.isNotBlank())
            assertTrue(profileEvent.pr("distinct_id").content != events.first().pr("distinct_id").content)
            val path = "C:\\Users\\alice\\secret.txt"
            val captured = CompletableDeferred<String>()
            val capture: suspend (String, ByteArray) -> Boolean = { _, body ->
                captured.complete(String(GZIPInputStream(ByteArrayInputStream(body)).readAllBytes()))
                true
            }
            val scrub = client(dir, on, capture, appRelease = "C:\\Users\\alice\\release")
            scrub.recordInteraction(path, 5.0)
            val interaction = payload(scrub.previewNextPayload()).props()
            assertEquals(FILTERED_TEXT, interaction.pr("name").content)
            assertEquals(FILTERED_TEXT, interaction.pr("app_release").content)
            val summary = "  $path " + "x".repeat(1200) + "  "
            val metricsJson = Json.parseToJsonElement("""{"path":"C:\\Users\\alice\\metrics.txt","count":7}""")
            scrub.submitBugReport(summary, includeMetrics = true, metricsJson = metricsJson)
            val batchEvents = payload(runBlocking { withTimeout(5_000) { captured.await() } }).events()
            assertEquals(2, batchEvents.size)
            assertAnonymousBatch(batchEvents)
            val props = batchEvents.single { it.pr("event").content == POSTHOG_BUG_REPORT_EVENT }.getValue("properties").jsonObject
            assertEquals(summary.trim().take(1000), props.pr("summary").content)
            assertTrue(props.pr("summary").content.contains("alice\\secret.txt"))
            assertEquals(
                FILTERED_TEXT,
                props
                    .getValue("metrics")
                    .jsonObject
                    .pr("path")
                    .content,
            )
        }

    @Test
    fun `flush saves a local copy uploads gzip and backs off on failures`() =
        withDir { dir ->
            val sent = mutableListOf<Pair<String, ByteArray>>()
            var fail = false
            val transport: suspend (String, ByteArray) -> Boolean = { url, body ->
                if (fail) throw IllegalStateException("offline")
                sent += url to body
                true
            }
            val buffer = TelemetryBatchRingBuffer(dir)
            val c = client(dir, on, transport, host = "https://example.test/", buffer = buffer)
            c.recordInteraction("story_page_scroll", 4.0)
            runBlocking { c.flushAsync().join() }
            assertEquals("https://example.test/batch/", sent.single().first)
            val uploaded = payload(String(GZIPInputStream(ByteArrayInputStream(sent.single().second)).readAllBytes()))
            assertEquals(POSTHOG_API_KEY, uploaded.pr("api_key").content)
            assertEquals(uploaded.events().map { it - "distinct_id" }, payload(buffer.read(buffer.list().single())).events())
            assertEquals(emptyList(), payload(c.previewNextPayload()).events())
            fail = true
            c.recordInteraction("story_page_scroll", 5.0)
            runBlocking { c.flushAsync().join() }
            assertEquals(1, sent.size)
            assertEquals(2, buffer.list().size)
            assertEquals(emptyList(), payload(c.previewNextPayload()).events())
            fail = false
            c.recordInteraction("story_page_scroll", 6.0)
            runBlocking { c.flushAsync().join() }
            assertEquals(1, sent.size)
            assertEquals(3, buffer.list().size)
            val falseClient = client(File(dir, "false"), on, { _, _ -> false })
            falseClient.recordInteraction("story_page_scroll", 1.0)
            runBlocking { falseClient.flushAsync().join() }
            assertEquals(emptyList(), payload(falseClient.previewNextPayload()).events())
            assertEquals(1, TelemetryBatchRingBuffer(File(dir, "false")).list().size)
            val httpBuffer = TelemetryBatchRingBuffer(File(dir, "http"))
            val insecure = client(dir, on, transport, host = "http://insecure.example.test", buffer = httpBuffer)
            insecure.recordInteraction("story_page_scroll", 4.0)
            runBlocking { insecure.flushAsync().join() }
            assertEquals(1, sent.size)
            assertEquals(emptyList(), httpBuffer.list())
            assertEquals(1, payload(insecure.previewNextPayload()).events().size)
        }

    @Test
    fun `cancelling the default transport closes the connection while the peer withholds its response`() =
        withStalledPeer(sendHeaders = false) { port, accepted, closed ->
            val returned = CountDownLatch(1)
            val job =
                launch(Dispatchers.Default) {
                    defaultPostHogTransport("http://127.0.0.1:$port/batch/", byteArrayOf(1, 2, 3))
                    returned.countDown()
                }
            assertTrue(accepted.await(5, TimeUnit.SECONDS))
            withTimeout(5_000) { job.cancelAndJoin() }
            assertTrue(job.isCancelled)
            assertTrue(closed.await(5, TimeUnit.SECONDS))
            assertEquals(1L, returned.count)
        }

    @Test
    fun `default transport times out and closes connection when peer sends headers and withholds body`() =
        withStalledPeer(sendHeaders = true) { port, _, closed ->
            val ok = withTimeout(5_000) { defaultPostHogTransport("http://127.0.0.1:$port/batch/", byteArrayOf(1, 2, 3), timeoutMs = 500L) }
            assertFalse(ok)
            assertTrue(closed.await(5, TimeUnit.SECONDS))
        }

    @Test
    fun `flush runs on IO dispatcher while staying a child of injected scope`() =
        withDir { dir ->
            val uiDispatcher = Executors.newSingleThreadExecutor { Thread(it, "fake-ui") }.asCoroutineDispatcher()
            val uiBlocked = CountDownLatch(1)
            val releaseUi = CountDownLatch(1)
            val uiScope = CoroutineScope(SupervisorJob() + uiDispatcher)
            try {
                uiScope.launch {
                    uiBlocked.countDown()
                    releaseUi.await(5, TimeUnit.SECONDS)
                }
                assertTrue(uiBlocked.await(5, TimeUnit.SECONDS))
                val transportThread = AtomicReference("")
                val ioClient =
                    client(dir, on, { _, _ ->
                        transportThread.set(Thread.currentThread().name)
                        true
                    }, scope = uiScope)
                ioClient.recordInteraction("story_page_scroll", 1.0)
                runBlocking { withTimeout(5_000) { ioClient.flushAsync().join() } }
                assertFalse(transportThread.get().contains("fake-ui"))
                releaseUi.countDown()
                val started = CountDownLatch(1)
                val cancelledClient =
                    client(dir, on, { _, _ ->
                        started.countDown()
                        awaitCancellation()
                    }, scope = uiScope)
                cancelledClient.recordInteraction("story_page_scroll", 2.0)
                val job = cancelledClient.flushAsync()
                assertTrue(started.await(5, TimeUnit.SECONDS))
                uiScope.cancel()
                runBlocking { withTimeout(5_000) { job.join() } }
                assertTrue(job.isCancelled)
            } finally {
                releaseUi.countDown()
                uiScope.cancel()
                uiDispatcher.close()
            }
        }

    @Test
    fun `queued telemetry honors later opt-outs before preview and upload`() =
        withDir { dir ->
            var prefs = TelemetryPreferences(interactionTiming = true, systemProfile = true)
            val buffer = TelemetryBatchRingBuffer(dir)
            val captured = CompletableDeferred<String>()
            val capture: suspend (String, ByteArray) -> Boolean = { _, body ->
                captured.complete(String(GZIPInputStream(ByteArrayInputStream(body)).readAllBytes()))
            }
            val c = PostHogTelemetryClient(buffer, { prefs }, "test", transport = capture)
            c.recordInteraction("story_page_scroll", 5.0)
            prefs = prefs.copy(systemProfile = false)
            val stripped = payload(c.previewNextPayload()).props()
            assertFalse(stripped.containsKey("os_name") || stripped.containsKey("renderer"))
            prefs = TelemetryPreferences()
            assertEquals(emptyList(), payload(c.previewNextPayload()).events())
            c.submitBugReport("froze")
            val batch = payload(runBlocking { withTimeout(5_000) { captured.await() } }).events()
            assertEquals(listOf(POSTHOG_BUG_REPORT_EVENT), batch.map { it.pr("event").content })
            assertAnonymousBatch(batch)
        }

    @Test
    fun `flush honors opt-outs completed while local save is blocked`() =
        withDir { dir ->
            val prefs = AtomicReference(TelemetryPreferences(interactionTiming = true, systemProfile = true))
            val sent = mutableListOf<String>()
            val pauseNext = AtomicBoolean(false)
            val savingStarted = AtomicReference(CountDownLatch(1))
            val releaseSave = AtomicReference(CountDownLatch(1))
            val pausedDir =
                object : File(dir.path) {
                    override fun listFiles(): Array<File>? {
                        if (pauseNext.compareAndSet(true, false)) {
                            savingStarted.get().countDown()
                            assertTrue(releaseSave.get().await(5, TimeUnit.SECONDS))
                        }
                        return super.listFiles()
                    }
                }
            val gatedClient =
                PostHogTelemetryClient(TelemetryBatchRingBuffer(pausedDir), { prefs.get() }, "test", transport = { _, body ->
                    sent += String(GZIPInputStream(ByteArrayInputStream(body)).readAllBytes())
                    true
                })

            fun flushDuringOptOut(nextPrefs: TelemetryPreferences) {
                savingStarted.set(CountDownLatch(1))
                releaseSave.set(CountDownLatch(1))
                pauseNext.set(true)
                gatedClient.recordInteraction("story_page_scroll", 5.0)
                val job = gatedClient.flushAsync()
                assertTrue(savingStarted.get().await(5, TimeUnit.SECONDS))
                prefs.set(nextPrefs)
                releaseSave.get().countDown()
                runBlocking { withTimeout(5_000) { job.join() } }
            }
            flushDuringOptOut(prefs.get().copy(systemProfile = false))
            val strippedProps = payload(sent.single()).props()
            assertFalse(strippedProps.containsKey("os_name") || strippedProps.containsKey("renderer"))
            flushDuringOptOut(TelemetryPreferences())
            assertEquals(1, sent.size)
            assertEquals(emptyList(), payload(gatedClient.previewNextPayload()).events())
        }

    @Test
    fun `shutdown settles a send held in flight and keeps its local copy`() =
        withDir { dir ->
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
            val started = CountDownLatch(1)
            val cancelled = CountDownLatch(1)
            val buffer = TelemetryBatchRingBuffer(dir)
            val client =
                client(dir, on, { _, _ ->
                    started.countDown()
                    try {
                        awaitCancellation()
                    } finally {
                        cancelled.countDown()
                    }
                }, buffer = buffer, scope = scope)
            client.submitBugReport("game froze")
            assertTrue(started.await(5, TimeUnit.SECONDS))
            assertEquals(1, buffer.list().size, "the local copy is saved before the upload starts")
            client.shutdown()
            assertEquals(0L, cancelled.count, "shutdown waits for the in-flight send to be cancelled")
        }

    @Test
    fun `flush revalidates prepared batch at dispatch and orders admission with preference updates`() =
        withDir { dir ->
            val store =
                TelemetryPreferencesStore(
                    dir,
                ).apply { update { TelemetryPreferences(interactionTiming = true, systemProfile = true) } }
            val sent = mutableListOf<String>()
            val pauseNext = AtomicBoolean(false)
            val prepared = AtomicReference(CountDownLatch(1))
            val release = AtomicReference(CountDownLatch(1))
            val c =
                PostHogTelemetryClient(
                    TelemetryBatchRingBuffer(dir),
                    { store.preferences.value },
                    "test",
                    transport = { _, body ->
                        sent += String(GZIPInputStream(ByteArrayInputStream(body)).readAllBytes())
                        true
                    },
                    preferenceLock = store.lock,
                    beforeDispatch = {
                        if (pauseNext.compareAndSet(true, false)) {
                            prepared.get().countDown()
                            assertTrue(release.get().await(5, TimeUnit.SECONDS))
                        }
                    },
                )
            prepared.set(CountDownLatch(1))
            release.set(CountDownLatch(1))
            pauseNext.set(true)
            c.recordInteraction("story_page_scroll", 5.0)
            val job1 = c.flushAsync()
            assertTrue(prepared.get().await(5, TimeUnit.SECONDS))
            store.update { it.copy(systemProfile = false) }
            release.get().countDown()
            runBlocking { withTimeout(5_000) { job1.join() } }
            val strippedProps = payload(sent.single()).props()
            assertFalse(strippedProps.containsKey("os_name") || strippedProps.containsKey("renderer"))

            prepared.set(CountDownLatch(1))
            release.set(CountDownLatch(1))
            pauseNext.set(true)
            c.recordInteraction("story_page_scroll", 6.0)
            val job2 = c.flushAsync()
            assertTrue(prepared.get().await(5, TimeUnit.SECONDS))
            val updateEntered = CountDownLatch(1)
            val allowUpdate = CountDownLatch(1)
            val updater =
                thread {
                    store.update {
                        updateEntered.countDown()
                        assertTrue(allowUpdate.await(5, TimeUnit.SECONDS))
                        it.copy(interactionTiming = false)
                    }
                }
            assertTrue(updateEntered.await(5, TimeUnit.SECONDS))
            release.get().countDown()
            Thread.sleep(20)
            assertEquals(1, sent.size)
            allowUpdate.countDown()
            updater.join(5_000)
            runBlocking { withTimeout(5_000) { job2.join() } }
            assertEquals(1, sent.size)
        }

    @Test
    fun `connection outcome and session lifecycle events are dropped unless their opt-ins are on`() =
        withDir { dir ->
            val state = AtomicReference(TelemetryPreferences(systemProfile = true))
            val c = PostHogTelemetryClient(TelemetryBatchRingBuffer(dir), { state.get() }, "1.2.3")
            c.recordConnectionOutcome("direct", true, false, "timeout", 25.0)
            assertEquals(emptyList(), eventNames(c))
            state.set(TelemetryPreferences(performanceMetrics = true, systemProfile = true))
            assertEquals(emptyList(), eventNames(c))
            state.set(TelemetryPreferences(performanceMetrics = true))
            c.recordSessionStart("jvm", 192)
            c.recordSessionEnd(cleanExit = true)
            assertEquals(emptyList(), eventNames(c))
            state.set(TelemetryPreferences(performanceMetrics = true, systemProfile = true))
            assertEquals(emptyList(), eventNames(c))
            c.recordConnectionOutcome("local_proxy", false, true, null, 12.5)
            c.recordSessionStart("native", 288)
            c.recordSessionEnd(cleanExit = true)
            assertEquals(listOf("connection_outcome", "app_session_start", "app_session_end"), eventNames(c))
            val outcome = payload(c.previewNextPayload()).eventProps(0)
            assertEquals("local_proxy", outcome.pr("mode").content)
            assertEquals(JsonPrimitive(false) to JsonPrimitive(true), outcome["sge_secure"] to outcome["success"])
            assertEquals(JsonPrimitive(12.5), outcome["connect_ms"])
            assertFalse(outcome.containsKey("error_category"))
            state.set(TelemetryPreferences(performanceMetrics = true, systemProfile = false))
            assertEquals(listOf("connection_outcome"), eventNames(c))
            state.set(TelemetryPreferences(performanceMetrics = false, systemProfile = true))
            assertEquals(listOf("app_session_start", "app_session_end"), eventNames(c))
            state.set(TelemetryPreferences())
            assertEquals(emptyList(), eventNames(c))
        }

    @Test
    fun `connection outcome and session lifecycle carry scrubbed fields with no PII`() =
        withDir { dir ->
            val prefs = AtomicReference(TelemetryPreferences(performanceMetrics = true, systemProfile = true))
            val hostname = runCatching { InetAddress.getLocalHost().hostName }.getOrNull().orEmpty()
            val character = "CharNameProbe"
            val path = "C:\\Users\\alice\\$character\\session.log"
            val runtime = "/Users/alice/$character/jvm"
            val c = PostHogTelemetryClient(TelemetryBatchRingBuffer(dir), { prefs.get() }, path)
            c.recordConnectionOutcome("direct", true, false, path, 42.5)
            c.recordSessionStart(runtime, 192)
            c.recordSessionEnd(cleanExit = false)
            val payloadText = c.previewNextPayload()
            val events = payload(payloadText).events()
            assertEquals(listOf("connection_outcome", "app_session_start", "app_session_end"), events.map { it.pr("event").content })
            assertAnonymousBatch(events)
            val outcome = events[0].getValue("properties").jsonObject
            val outcomeKeys =
                setOf("\$process_person_profile", "app_release", "mode", "sge_secure", "success") +
                    setOf("error_category", "connect_ms", "\$geoip_disable")
            assertEquals(outcomeKeys, outcome.keys)
            assertEquals("direct" to "unknown", outcome.pr("mode").content to outcome.pr("error_category").content)
            assertEquals(FILTERED_TEXT, outcome.pr("app_release").content)
            assertEquals(JsonPrimitive(true) to JsonPrimitive(false), outcome["sge_secure"] to outcome["success"])
            assertEquals(JsonPrimitive(42.5), outcome["connect_ms"])
            val start = events[1].getValue("properties").jsonObject
            val startKeys =
                setOf("\$process_person_profile", "app_release", "os_name", "arch", "renderer", "runtime", "display_dpi", "\$geoip_disable")
            assertEquals(startKeys, start.keys)
            listOf("os_name", "arch", "renderer").forEach { assertTrue(start.pr(it).content.isNotBlank()) }
            assertEquals(FILTERED_TEXT to "unknown", start.pr("app_release").content to start.pr("runtime").content)
            assertEquals(JsonPrimitive(192), start["display_dpi"])
            val end = events[2].getValue("properties").jsonObject
            assertEquals(setOf("\$process_person_profile", "app_release", "clean_exit", "\$geoip_disable"), end.keys)
            assertEquals(FILTERED_TEXT, end.pr("app_release").content)
            assertEquals(JsonPrimitive(false), end["clean_exit"])
            listOf(hostname, character, "alice", "session.log", "C:\\Users").filter { it.isNotBlank() }.forEach { secret ->
                assertFalse(payloadText.contains(secret), "payload leaked $secret")
            }
        }

    @Test
    fun `startup session wiring emits one start event with the Tao renderer`() =
        withDir { dir ->
            val prefs = AtomicReference(TelemetryPreferences(systemProfile = true))
            val names = listOf(TaoRenderBackend.METAL, TaoRenderBackend.OPENGL, null).map(::desktopRendererName)
            assertEquals(listOf("metal", "opengl", "unknown"), names)
            val activeRenderer = AtomicReference("unknown")
            val recorded = AtomicBoolean(false)
            val c = PostHogTelemetryClient(TelemetryBatchRingBuffer(dir), { prefs.get() }, "1.2.3", renderer = { activeRenderer.get() })
            recordStartupSession(null, activeRenderer, recorded, c)
            assertEquals(emptyList(), payload(c.previewNextPayload()).events())
            recordStartupSession(TaoRenderBackend.METAL, activeRenderer, recorded, c)
            assertEquals("metal", activeRenderer.get())
            recordStartupSession(TaoRenderBackend.OPENGL, activeRenderer, recorded, c)
            assertEquals("opengl", activeRenderer.get())
            val start = payload(c.previewNextPayload()).eventProps(0)
            assertEquals(1, payload(c.previewNextPayload()).events().size)
            assertEquals("metal", start.pr("renderer").content)
        }

    @Test
    fun `constrained connection and session fields reject PII forms`() =
        withDir { dir ->
            val prefs = AtomicReference(TelemetryPreferences(performanceMetrics = true, systemProfile = true))
            val hostname = runCatching { InetAddress.getLocalHost().hostName }.getOrNull().orEmpty()
            val character = "CharNameProbe"
            val pii = listOf(hostname, character, "session.log").filter { it.isNotBlank() }
            val c = PostHogTelemetryClient(TelemetryBatchRingBuffer(dir), { prefs.get() }, character, renderer = { character })
            pii.forEach { c.recordConnectionOutcome(it, true, false, "timeout", 1.0) }
            assertEquals(emptyList(), payload(c.previewNextPayload()).events())
            c.recordConnectionOutcome("direct", true, false, "timeout", 2.0)
            pii.forEach { c.recordConnectionOutcome("local_proxy", false, false, it, 3.0) }
            c.recordSessionStart(character, 192)
            c.recordSessionEnd(cleanExit = true)
            val payloadText = c.previewNextPayload()
            val events = payload(payloadText).events()
            assertEquals(3 + pii.size, events.size)
            val outcomes = events.filter { it.pr("event").content == "connection_outcome" }
            val firstOutcome = outcomes.first().getValue("properties").jsonObject
            assertEquals("direct" to "timeout", firstOutcome.pr("mode").content to firstOutcome.pr("error_category").content)
            outcomes.drop(1).forEach { event ->
                val props = event.getValue("properties").jsonObject
                assertEquals("local_proxy" to "unknown", props.pr("mode").content to props.pr("error_category").content)
            }
            val start = events.single { it.pr("event").content == "app_session_start" }.getValue("properties").jsonObject
            assertEquals(FILTERED_TEXT, start.pr("app_release").content)
            assertEquals("unknown" to "unknown", start.pr("runtime").content to start.pr("renderer").content)
            pii.forEach { assertFalse(payloadText.contains(it), "payload leaked $it") }
        }

    @Test
    fun `release and platform fields only emit known values`() =
        withDir { dir ->
            val prefs = AtomicReference(TelemetryPreferences(systemProfile = true))
            val buffer = TelemetryBatchRingBuffer(dir)
            listOf(
                Triple("7-home.example", "7-home.example", "2026-session.log") to Triple(FILTERED_TEXT, "unknown", "unknown"),
                Triple("2026-session.log", "2026-session.log", "7-home.example") to Triple(FILTERED_TEXT, "unknown", "unknown"),
                Triple("3.1.0-beta.21", "Windows 11", "amd64") to Triple("3.1.0-beta.21", "windows", "x64"),
                Triple("3.1.0", "Linux", "x86_64") to Triple("3.1.0", "linux", "x64"),
                Triple("0.0.0-dev", "Mac OS X", "aarch64") to Triple("0.0.0-dev", "macos", "arm64"),
            ).forEach { (input, expected) ->
                val (release, os, arch) = input
                val c = PostHogTelemetryClient(buffer, { prefs.get() }, release, osName = { os }, arch = { arch })
                c.recordSessionStart("jvm", 96)
                val text = c.previewNextPayload()
                val props = payload(text).eventProps(0)
                assertEquals(expected, Triple(props.pr("app_release").content, props.pr("os_name").content, props.pr("arch").content))
                if (expected.first == FILTERED_TEXT) {
                    listOf(release, os, arch).forEach { assertFalse(text.contains(it), "payload leaked $it") }
                }
            }
        }

    @Test
    fun `display dpi converts Tao scale using each platform reference dpi`() {
        assertEquals(96, displayDpiFromScale(1f, "Windows 11"))
        assertEquals(144, displayDpiFromScale(1.5f, "Windows 11"))
        assertEquals(96, displayDpiFromScale(1f, "Linux"))
        assertEquals(72, displayDpiFromScale(1f, "Mac OS X"))
        assertEquals(144, displayDpiFromScale(2f, "Mac OS X"))
        assertEquals(96, displayDpiFromScale(null, "Windows 11"))
    }

    @Test
    fun `desktop cleanup reports clean exit only when startup completes normally`() =
        withDir { dir ->
            fun cleanExit(throwDuringStartup: Boolean): JsonPrimitive {
                val sub = File(dir, if (throwDuringStartup) "failed" else "ok").apply { mkdirs() }
                val prefs = TelemetryPreferencesStore(sub).apply { update { it.copy(systemProfile = true) } }
                val batches = TelemetryBatchRingBuffer(File(sub, "batches"))
                val uploaded = AtomicReference<String?>(null)
                val c =
                    PostHogTelemetryClient(batches, { prefs.preferences.value }, "1.2.3", transport = { _, body ->
                        uploaded.set(String(GZIPInputStream(ByteArrayInputStream(body)).readAllBytes()))
                        true
                    })
                val outcome =
                    runCatching {
                        runWithDesktopCleanups { cleanups, exit ->
                            val monitor = PerformanceMonitor(initialEnabled = false)
                            registerTelemetryCleanups(TelemetryServices(prefs, batches, c), monitor, { 0 to 0 }, cleanups, exit)
                            if (throwDuringStartup) throw IllegalStateException("startup failed")
                        }
                    }
                assertEquals(throwDuringStartup, outcome.isFailure)
                val end = payload(checkNotNull(uploaded.get())).events().single { it.pr("event").content == "app_session_end" }
                return end.getValue("properties").jsonObject["clean_exit"] as JsonPrimitive
            }
            assertEquals(JsonPrimitive(false), cleanExit(true))
            assertEquals(JsonPrimitive(true), cleanExit(false))
        }
}
