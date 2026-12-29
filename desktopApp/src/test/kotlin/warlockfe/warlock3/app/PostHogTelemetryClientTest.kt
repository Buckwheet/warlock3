package warlockfe.warlock3.app

import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.runComposeUiTest
import dev.nucleusframework.updater.UpdateResult
import dev.nucleusframework.updater.exception.NetworkException
import dev.nucleusframework.window.tao.TaoRenderBackend
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.io.files.SystemFileSystem
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import warlockfe.warlock3.app.updater.reportUpdaterCheckOutcome
import warlockfe.warlock3.compose.crash.CrashReporting
import warlockfe.warlock3.compose.ui.window.InteractionProfiling
import warlockfe.warlock3.compose.ui.window.StreamDiagnostics
import warlockfe.warlock3.compose.ui.window.WindowFrameTelemetry
import warlockfe.warlock3.compose.ui.window.WindowFrameTiming
import warlockfe.warlock3.compose.util.SentryCrashReporter
import java.io.ByteArrayInputStream
import java.io.File
import java.io.InputStream
import java.io.OutputStream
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
import kotlin.test.assertSame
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
    fun `session health includes finite CPU fields and omits missing or non-finite ones`() =
        withDir { dir ->
            val prefs = AtomicReference(TelemetryPreferences(performanceMetrics = true))
            val cpuKeys = listOf("process_cpu_pct", "ui_thread_cpu_pct", "gc_thread_cpu_pct", "network_thread_cpu_pct")

            fun PostHogTelemetryClient.health(
                process: Double? = null,
                ui: Double? = null,
                gc: Double? = null,
                network: Double? = null,
            ) = recordSessionHealth(60.0, 16.0, 100, 256, 5, 1, 2, process, ui, gc, network)

            fun clientAt(name: String) = PostHogTelemetryClient(TelemetryBatchRingBuffer(File(dir, name)), { prefs.get() }, "9.9.9")
            val live = clientAt("live").also { it.health(12.5, 3.25, 1.75, 0.5) }
            val props = payload(live.previewNextPayload()).props()
            assertEquals(listOf("12.5", "3.25", "1.75", "0.5"), cpuKeys.map { props.getValue(it).jsonPrimitive.content })
            val omitted = clientAt("omitted").also { it.health(ui = Double.NaN, gc = Double.POSITIVE_INFINITY) }
            val omittedProps = payload(omitted.previewNextPayload()).props()
            cpuKeys.forEach { assertFalse(omittedProps.containsKey(it), "expected $it to be omitted") }
            prefs.set(TelemetryPreferences())
            val off = clientAt("off").also { it.health(12.5, 3.25, 1.75, 0.5) }
            prefs.set(TelemetryPreferences(performanceMetrics = true))
            assertEquals(emptyList(), payload(off.previewNextPayload()).events())
        }

    @Test
    fun `session health includes finite memory fields and omits missing or non-finite ones`() =
        withDir { dir ->
            val keys = listOf("post_gc_live_mb", "off_heap_mb", "direct_buffer_mb")
            val live =
                client(File(dir, "on"), TelemetryPreferences(performanceMetrics = true)).apply {
                    recordSessionHealth(60.0, 16.0, 100, 256, 5, 1, 2, postGcLiveMb = 42.5, offHeapMb = 100.25, directBufferMb = 3.75)
                    recordSessionHealth(60.0, 16.0, 100, 256, 5, 1, 2, postGcLiveMb = Double.NaN, offHeapMb = Double.POSITIVE_INFINITY)
                    recordSessionHealth(60.0, 16.0, 100, 256, 5, 1, 2, threadCount = 42, privateBytesMb = 123.5)
                    for (bad in listOf(Double.NaN, Double.POSITIVE_INFINITY, Double.NEGATIVE_INFINITY)) {
                        recordSessionHealth(60.0, 16.0, 100, 256, 5, 1, 2, privateBytesMb = bad)
                    }
                }
            val batch = payload(live.previewNextPayload())
            assertEquals(listOf("42.5", "100.25", "3.75"), keys.map { batch.eventProps(0).pr(it).content })
            keys.forEach { assertFalse(batch.eventProps(1).containsKey(it)) }
            val p2 = batch.eventProps(2)
            assertEquals(JsonPrimitive(123.5) to JsonPrimitive(42), p2["private_bytes_mb"] to p2["thread_count"])
            assertEquals(6, batch.events().size)
            for (i in 3..5) assertFalse("private_bytes_mb" in batch.eventProps(i) || "thread_count" in batch.eventProps(i))
            val offPrefs = AtomicReference(TelemetryPreferences())
            val off = PostHogTelemetryClient(TelemetryBatchRingBuffer(File(dir, "off")), { offPrefs.get() }, "1.2.3")
            off.recordSessionHealth(60.0, 16.0, 100, 256, 5, 1, 2, postGcLiveMb = 42.5, threadCount = 42, privateBytesMb = 123.5)
            offPrefs.set(TelemetryPreferences(performanceMetrics = true))
            assertEquals(emptyList(), payload(off.previewNextPayload()).events())
        }

    @Test
    fun `window frame metrics anonymize known kinds and never reveal custom titles`() =
        withDir { dir ->
            assertEquals("main", anonymizeWindowKind("main"))
            assertEquals("main", anonymizeWindowKind("story"))
            assertEquals("thoughts", anonymizeWindowKind("thoughts"))
            assertEquals("room", anonymizeWindowKind("room"))
            assertEquals("group_hud", anonymizeWindowKind("group_hud"))
            assertEquals("panel", anonymizeWindowKind("panel"))
            assertEquals("other", anonymizeWindowKind("SecretCharacterChat"))
            assertEquals("other", anonymizeWindowKind("Room"))
            assertEquals("other", anonymizeWindowKind(" room"))
            assertEquals("other", anonymizeWindowKind("room "))
            assertEquals("other", anonymizeWindowKind("MAIN"))
            assertEquals("other", anonymizeWindowKind(""))
            assertEquals("other", anonymizeWindowKind(null))

            val prefs = AtomicReference(TelemetryPreferences(performanceMetrics = true))
            for ((index, variant) in listOf("SecretCharacterChat", "Room", " room ", "MAIN").withIndex()) {
                val c = PostHogTelemetryClient(TelemetryBatchRingBuffer(File(dir, "variant-$index")), { prefs.get() }, "1.2.3")
                c.recordWindowFrameMetrics(variant, 12.5, 30.0, 4, 100, 3)
                c.flushWindowFrameMetrics()
                val payloadText = c.previewNextPayload()
                val event = payload(payloadText).events().single()
                assertEquals("window_frame_metrics", event.pr("event").content)
                assertEquals(
                    "other",
                    event
                        .getValue("properties")
                        .jsonObject
                        .getValue("windows")
                        .let { (it as JsonArray).single().jsonObject }
                        .pr("window_kind")
                        .content,
                )
                assertFalse(payloadText.contains(variant), "payload leaked custom window title")
            }

            val title = "SecretCharacterChat"
            val c = PostHogTelemetryClient(TelemetryBatchRingBuffer(File(dir, "single")), { prefs.get() }, "1.2.3")
            c.recordWindowFrameMetrics(title, 12.5, 30.0, 4, 100, 3)
            c.flushWindowFrameMetrics()
            val payloadText = c.previewNextPayload()
            val props = payload(payloadText).props()
            assertEquals(
                "window_frame_metrics",
                payload(payloadText)
                    .events()
                    .single()
                    .pr("event")
                    .content,
            )
            assertEquals("other", ((props.getValue("windows") as JsonArray).single().jsonObject).pr("window_kind").content)
            assertFalse(payloadText.contains(title), "payload leaked custom window title")
        }

    @Test
    fun `window frame metrics are dropped unless performance metrics is on`() =
        withDir { dir ->
            val prefs = AtomicReference(TelemetryPreferences(interactionTiming = true, systemProfile = true))
            val c = PostHogTelemetryClient(TelemetryBatchRingBuffer(dir), { prefs.get() }, "1.2.3")
            c.recordWindowFrameMetrics("main", 12.5, 30.0, 4, 100, 3)
            assertEquals(emptyList(), payload(c.previewNextPayload()).events())
            // An event recorded without consent must not resurface after a later opt-in.
            prefs.set(TelemetryPreferences(performanceMetrics = true, systemProfile = true))
            assertEquals(emptyList(), payload(c.previewNextPayload()).events())

            // A queued event honors a later opt-out and strips system profile fields when disabled.
            val livePrefs = AtomicReference(TelemetryPreferences(performanceMetrics = true, systemProfile = true))
            val live = PostHogTelemetryClient(TelemetryBatchRingBuffer(File(dir, "live")), { livePrefs.get() }, "1.2.3")
            live.recordWindowFrameMetrics("thoughts", 8.0, 20.0, 2, 50, 1)
            live.flushWindowFrameMetrics()
            val profiled =
                payload(live.previewNextPayload())
                    .events()
                    .single()
                    .getValue("properties")
                    .jsonObject
            assertTrue(profiled.pr("os_name").content.isNotBlank() && profiled.pr("renderer").content.isNotBlank())
            livePrefs.set(TelemetryPreferences(performanceMetrics = true, systemProfile = false))
            val stripped =
                payload(live.previewNextPayload())
                    .events()
                    .single()
                    .getValue("properties")
                    .jsonObject
            assertFalse(stripped.containsKey("os_name") || stripped.containsKey("renderer"))
            livePrefs.set(TelemetryPreferences(performanceMetrics = false, systemProfile = true))
            assertEquals(emptyList(), payload(live.previewNextPayload()).events())
        }

    @Test
    fun `window frame metrics sum every numeric field into one app-wide event`() =
        withDir { dir ->
            val prefs = AtomicReference(TelemetryPreferences(performanceMetrics = true))
            val c = PostHogTelemetryClient(TelemetryBatchRingBuffer(dir), { prefs.get() }, "1.2.3")
            c.recordWindowFrameMetrics("group_hud", 16.75, 42.5, 7, 1234, 9)
            // #271: nothing per window; the app-wide aggregate leaves at the 15-minute mark.
            assertEquals(emptyList(), payload(c.previewNextPayload()).events())
            c.flushWindowFrameMetrics()
            val event = payload(c.previewNextPayload()).events().single()
            assertAnonymousBatch(listOf(event))
            val props = event.getValue("properties").jsonObject
            assertEquals("window_frame_metrics" to "1.2.3", event.pr("event").content to props.pr("app_release").content)
            val row = (props.getValue("windows") as JsonArray).single().jsonObject
            assertEquals("group_hud", row.pr("window_kind").content)
            assertEquals(JsonPrimitive(1), row["window_count"])
            assertEquals(JsonPrimitive(16.75) to JsonPrimitive(42.5), row["frame_p95_ms"] to row["frame_max_ms"])
            assertEquals(JsonPrimitive(7L), row["recompose_count"])
            assertEquals(JsonPrimitive(1234L), row["line_count"])
            assertFalse(props.containsKey("os_name") || props.containsKey("renderer"))
        }

    @Test
    fun `interaction probes feed one summary with canonical names and numeric counts`() =
        withDir { dir ->
            assertEquals(
                listOf("tab_switch", "window_drag_gap", "find_in_window_ms"),
                listOf(
                    InteractionProfiling.TAB_SWITCH,
                    InteractionProfiling.WINDOW_DRAG_GAP,
                    InteractionProfiling.FIND_IN_WINDOW_MS,
                ),
            )
            val c = client(dir, on)
            c.recordTabSwitch(18.5, 4)
            c.recordWindowDragGap(42.25)
            c.recordFindInWindow(9.5, 240)
            // #270: nothing is sent per measurement; the summary leaves at the hour or the session end.
            assertEquals(emptyList(), payload(c.previewNextPayload()).events())
            c.flushInteractionSummary()
            val events = payload(c.previewNextPayload()).events()
            assertAnonymousBatch(events)
            assertEquals(listOf("interaction_summary"), events.map { it.pr("event").content })
            val props = events.single().getValue("properties").jsonObject
            val rows = (props.getValue("interactions") as JsonArray).map { it.jsonObject }
            // One row per name, sorted by name.
            assertEquals(
                listOf("find_in_window_ms", "tab_switch", "window_drag_gap"),
                rows.map { it.pr("name").content },
            )
            assertEquals(
                listOf(JsonPrimitive(9.5), JsonPrimitive(18.5), JsonPrimitive(42.25)),
                rows.map { it["avg_ms"] },
            )
            assertEquals(listOf(JsonPrimitive(240L), JsonPrimitive(4L), JsonPrimitive(0L)), rows.map { it["items_max"] })
            rows.forEach { row ->
                assertEquals(
                    setOf("\$process_person_profile", "app", "app_release", "channel", "schema", "interactions", "\$geoip_disable"),
                    props.keys,
                )
                assertEquals(JsonPrimitive(1L), row["count"])
                assertEquals(row["avg_ms"], row["max_ms"])
            }
            // p95 of one value is the upper end of the fixed range holding it: 9.5 in [8,16),
            // 18.5 in [16,33), 42.25 in [33,50).
            assertEquals(
                listOf(JsonPrimitive(16.0), JsonPrimitive(33.0), JsonPrimitive(50.0)),
                rows.map { it["p95_ms"] },
            )
        }

    @Test
    fun `interaction probes are dropped without consent and never carry query or window title`() =
        withDir { dir ->
            val prefs = AtomicReference(TelemetryPreferences())
            val c = PostHogTelemetryClient(TelemetryBatchRingBuffer(dir), { prefs.get() }, "1.2.3")
            c.recordTabSwitch(18.5, 4)
            c.recordWindowDragGap(42.25)
            c.recordFindInWindow(9.5, 240)
            assertEquals(emptyList(), payload(c.previewNextPayload()).events())
            // Values collected without consent are not kept: opting in later starts from nothing.
            prefs.set(TelemetryPreferences(interactionTiming = true))
            c.flushInteractionSummary()
            assertEquals(emptyList(), payload(c.previewNextPayload()).events())

            val query = "secret search query probe"
            val title = "SecretCharacterChat"
            val livePrefs = AtomicReference(TelemetryPreferences(interactionTiming = true, systemProfile = true))
            val live =
                PostHogTelemetryClient(
                    TelemetryBatchRingBuffer(File(dir, "live")),
                    { livePrefs.get() },
                    "1.2.3",
                    renderer = { title },
                    osName = { title },
                )
            live.recordTabSwitch(18.5, 4)
            live.recordWindowDragGap(42.25)
            live.recordFindInWindow(9.5, 240)
            live.flushInteractionSummary()
            livePrefs.set(TelemetryPreferences(interactionTiming = true))
            val payloadText = live.previewNextPayload()
            val events = payload(payloadText).events()
            assertEquals(1, events.size)
            assertAnonymousBatch(events)
            assertFalse(payloadText.contains(query), "payload leaked search query")
            assertFalse(payloadText.contains(title), "payload leaked custom window title")
            events.forEach { e ->
                assertFalse(e.getValue("properties").jsonObject.containsKey("query"))
                assertFalse(e.getValue("properties").jsonObject.containsKey("window_title"))
            }
            livePrefs.set(TelemetryPreferences())
            assertEquals(emptyList(), payload(live.previewNextPayload()).events())
        }

    @Test
    fun `scrollback depth bucket covers every boundary`() {
        assertEquals("<1k", scrollbackDepthBucket(0))
        assertEquals("<1k", scrollbackDepthBucket(999))
        assertEquals("1k-5k", scrollbackDepthBucket(1000))
        assertEquals("1k-5k", scrollbackDepthBucket(4999))
        assertEquals("5k-20k", scrollbackDepthBucket(5000))
        assertEquals("5k-20k", scrollbackDepthBucket(19999))
        assertEquals("20k+", scrollbackDepthBucket(20000))
        assertEquals("20k+", scrollbackDepthBucket(250000))
    }

    @Test
    fun `gc pause spike emits the first only at threshold and sums the rest`() =
        withDir { dir ->
            val prefs = AtomicReference(TelemetryPreferences(performanceMetrics = true))
            val c = PostHogTelemetryClient(TelemetryBatchRingBuffer(dir), { prefs.get() }, "1.2.3")
            c.recordGcPauseSpike(99L, 128L, 512L, 3, 1234)
            assertEquals(emptyList(), payload(c.previewNextPayload()).events())

            c.recordGcPauseSpike(100L, 128L, 512L, 3, 1234)
            c.recordGcPauseSpike(100L, 128L, 512L, 3, 20000)
            c.recordGcPauseSpike(200L, 64L, 256L, 1, 999)
            val batch = payload(c.previewNextPayload())
            // #271: the first of the kind goes out as today; later ones are summed hourly.
            assertEquals(1, batch.events().size)
            assertAnonymousBatch(batch.events())
            val event = batch.events().first()
            val props = event.getValue("properties").jsonObject
            assertEquals("gc_pause_spike" to "1.2.3", event.pr("event").content to props.pr("app_release").content)
            assertEquals("1k-5k", props.pr("scrollback_depth_bucket").content)
            assertEquals(JsonPrimitive(100L) to JsonPrimitive(128L), props["gc_delta_time_ms"] to props["heap_used_mb"])
            assertEquals(JsonPrimitive(512L), props["heap_max_mb"])
            assertEquals(JsonPrimitive(3) to JsonPrimitive(1234), props["connected_tabs"] to props["total_scrollback_lines"])
            assertFalse(props.containsKey("os_name") || props.containsKey("renderer"))

            c.flushSpikeSummary()
            val summary = payload(c.previewNextPayload()).events().single { it.pr("event").content == "spike_summary" }
            val row = (summary.getValue("properties").jsonObject.getValue("spikes") as JsonArray).single().jsonObject
            assertEquals("gc_pause_spike", row.pr("name").content)
            assertEquals(JsonPrimitive(2L), row["count"])
            assertEquals(JsonPrimitive(200.0), row["max_value"])
        }

    @Test
    fun `gc pause spike is dropped unless performance metrics is on and strips system profile when off`() =
        withDir { dir ->
            val offPrefs = AtomicReference(TelemetryPreferences(interactionTiming = true, systemProfile = true))
            val off = PostHogTelemetryClient(TelemetryBatchRingBuffer(File(dir, "off")), { offPrefs.get() }, "1.2.3")
            off.recordGcPauseSpike(150L, 128L, 512L, 3, 1234)
            assertEquals(emptyList(), payload(off.previewNextPayload()).events())
            offPrefs.set(TelemetryPreferences(performanceMetrics = true, systemProfile = true))
            assertEquals(emptyList(), payload(off.previewNextPayload()).events())

            val livePrefs = AtomicReference(TelemetryPreferences(performanceMetrics = true, systemProfile = true))
            val live = PostHogTelemetryClient(TelemetryBatchRingBuffer(File(dir, "live")), { livePrefs.get() }, "1.2.3")
            live.recordGcPauseSpike(150L, 128L, 512L, 3, 1234)
            val profiled = payload(live.previewNextPayload()).props()
            assertTrue(profiled.pr("os_name").content.isNotBlank() && profiled.pr("renderer").content.isNotBlank())
            livePrefs.set(TelemetryPreferences(performanceMetrics = true, systemProfile = false))
            val stripped = payload(live.previewNextPayload()).props()
            assertFalse(stripped.containsKey("os_name") || stripped.containsKey("renderer"))
            livePrefs.set(TelemetryPreferences(performanceMetrics = false, systemProfile = true))
            assertEquals(emptyList(), payload(live.previewNextPayload()).events())
        }

    @Test
    fun `stream parse spike emits the first only at threshold and sums the rest`() =
        withDir { dir ->
            val prefs = AtomicReference(TelemetryPreferences(performanceMetrics = true))
            val c = PostHogTelemetryClient(TelemetryBatchRingBuffer(dir), { prefs.get() }, "1.2.3")
            c.recordStreamParseSpike(24.9, 12, 4)
            c.recordStreamParseSpike(Double.NaN, 12, 4)
            c.recordStreamParseSpike(Double.POSITIVE_INFINITY, 12, 4)
            assertEquals(emptyList(), payload(c.previewNextPayload()).events())

            c.recordStreamParseSpike(25.0, 12, 4)
            c.recordStreamParseSpike(38.5, 0, 7)
            val batch = payload(c.previewNextPayload())
            // #271: the first of the kind goes out as today; later ones are summed hourly.
            assertEquals(1, batch.events().size)
            assertAnonymousBatch(batch.events())
            val event = batch.events().first()
            val props = event.getValue("properties").jsonObject
            assertEquals("stream_parse_spike" to "1.2.3", event.pr("event").content to props.pr("app_release").content)
            assertEquals(JsonPrimitive(25.0) to JsonPrimitive(12), props["duration_ms"] to props["highlight_rule_count"])
            assertEquals(JsonPrimitive(4), props["alteration_rule_count"])
            assertEquals(
                setOf(
                    "\$process_person_profile",
                    "app",
                    "app_release",
                    "channel",
                    "schema",
                    "duration_ms",
                    "highlight_rule_count",
                    "alteration_rule_count",
                    "\$geoip_disable",
                ),
                props.keys,
            )

            c.flushSpikeSummary()
            val summary = payload(c.previewNextPayload()).events().single { it.pr("event").content == "spike_summary" }
            val row = (summary.getValue("properties").jsonObject.getValue("spikes") as JsonArray).single().jsonObject
            assertEquals("stream_parse_spike", row.pr("name").content)
            assertEquals(JsonPrimitive(1L), row["count"])
            assertEquals(JsonPrimitive(38.5), row["max_value"])
            assertEquals(JsonPrimitive(0L), row["items_max"])
        }

    @Test
    fun `stream queue backlog emits the first only above threshold and sums the rest`() =
        withDir { dir ->
            val prefs = AtomicReference(TelemetryPreferences(performanceMetrics = true))
            val c = PostHogTelemetryClient(TelemetryBatchRingBuffer(dir), { prefs.get() }, "1.2.3")
            c.recordStreamQueueBacklog(100)
            assertEquals(emptyList(), payload(c.previewNextPayload()).events())

            c.recordStreamQueueBacklog(101)
            c.recordStreamQueueBacklog(250)
            // #271: the first of the kind goes out as today; later ones are summed hourly.
            val batch = payload(c.previewNextPayload())
            assertEquals(1, batch.events().size)
            assertAnonymousBatch(batch.events())
            val event = batch.events().first()
            val props = event.getValue("properties").jsonObject
            assertEquals("stream_queue_backlog" to "1.2.3", event.pr("event").content to props.pr("app_release").content)
            assertEquals(JsonPrimitive(101), props["max_queue_depth"])
            assertFalse(props.containsKey("os_name") || props.containsKey("renderer"))

            c.flushSpikeSummary()
            val summary = payload(c.previewNextPayload()).events().single { it.pr("event").content == "spike_summary" }
            val row = (summary.getValue("properties").jsonObject.getValue("spikes") as JsonArray).single().jsonObject
            assertEquals("stream_queue_backlog", row.pr("name").content)
            assertEquals(JsonPrimitive(1L), row["count"])
            assertEquals(JsonPrimitive(250.0), row["max_value"])
        }

    @Test
    fun `stream diagnostics are dropped unless performance metrics is on and strip system profile when off`() =
        withDir { dir ->
            val offPrefs = AtomicReference(TelemetryPreferences(interactionTiming = true, systemProfile = true))
            val off = PostHogTelemetryClient(TelemetryBatchRingBuffer(File(dir, "off")), { offPrefs.get() }, "1.2.3")
            off.recordStreamParseSpike(150.0, 12, 4)
            off.recordStreamQueueBacklog(500)
            assertEquals(emptyList(), payload(off.previewNextPayload()).events())
            // Events recorded without consent must not resurface in the queue after a later opt-in.
            offPrefs.set(TelemetryPreferences(performanceMetrics = true, systemProfile = true))
            assertEquals(emptyList(), payload(off.previewNextPayload()).events())

            val livePrefs = AtomicReference(TelemetryPreferences(performanceMetrics = true, systemProfile = true))
            val live = PostHogTelemetryClient(TelemetryBatchRingBuffer(File(dir, "live")), { livePrefs.get() }, "1.2.3")
            live.recordStreamParseSpike(150.0, 12, 4)
            live.recordStreamQueueBacklog(500)
            val profiled = payload(live.previewNextPayload()).events()
            assertEquals(listOf("stream_parse_spike", "stream_queue_backlog"), profiled.map { it.pr("event").content })
            profiled.forEach { event ->
                val props = event.getValue("properties").jsonObject
                assertTrue(props.pr("os_name").content.isNotBlank() && props.pr("renderer").content.isNotBlank())
            }
            livePrefs.set(TelemetryPreferences(performanceMetrics = true, systemProfile = false))
            val stripped = payload(live.previewNextPayload()).events()
            assertEquals(listOf("stream_parse_spike", "stream_queue_backlog"), stripped.map { it.pr("event").content })
            stripped.forEach { event ->
                val props = event.getValue("properties").jsonObject
                assertFalse(props.containsKey("os_name") || props.containsKey("renderer"))
            }
            livePrefs.set(TelemetryPreferences(performanceMetrics = false, systemProfile = true))
            assertEquals(emptyList(), payload(live.previewNextPayload()).events())
        }

    @Test
    fun `performance telemetry emits gc pause spikes and stream diagnostics hooks`() =
        withDir { dir ->
            val prefs = TelemetryPreferences(performanceMetrics = true)
            val c = PostHogTelemetryClient(TelemetryBatchRingBuffer(dir), { prefs }, "1.2.3")
            var gc = GcTotals(1, 100)
            var scrollback: Int? = 20000
            var connected: Int? = 3
            val monitor =
                PerformanceMonitor(
                    gcReader = { gc },
                    totalScrollbackLines = { scrollback },
                    connectedTabs = { connected },
                    memoryDispatcher = Dispatchers.Unconfined,
                )
            monitor.setPerformanceTelemetry(c)
            runBlocking { monitor.recordSessionHealth(2, 4) }
            gc = GcTotals(3, 330)
            runBlocking { monitor.recordSessionHealth(2, 4) }
            val batch = payload(c.previewNextPayload())
            assertEquals(listOf("session_health", "session_health", "gc_pause_spike"), batch.events().map { it.pr("event").content })
            assertEquals("20k+", batch.eventProps(1).pr("scrollback_depth_bucket").content)
            val spike = batch.eventProps(2)
            val keys = listOf("gc_delta_time_ms", "connected_tabs", "total_scrollback_lines", "scrollback_depth_bucket")
            assertEquals(listOf("230", "3", "20000", "20k+"), keys.map { spike.pr(it).content })
            try {
                applyTelemetryPreferences(prefs, c)
                StreamDiagnostics.recordParseSpike(40.0, 12, 4)
                StreamDiagnostics.recordQueueBacklog(150)
                val after = payload(c.previewNextPayload())
                assertEquals(listOf("stream_parse_spike", "stream_queue_backlog"), after.events().drop(3).map { it.pr("event").content })
                applyTelemetryPreferences(TelemetryPreferences(performanceMetrics = false), c)
                StreamDiagnostics.recordParseSpike(40.0, 12, 4)
                StreamDiagnostics.recordQueueBacklog(150)
                assertEquals(5, payload(c.previewNextPayload()).events().size, "an opted-out hook must not fire")
            } finally {
                applyTelemetryPreferences(TelemetryPreferences(), c)
            }
        }

    @Test
    fun `proxy handoff app startup and updater events serialize every field`() =
        withDir { dir ->
            val prefs = AtomicReference(TelemetryPreferences(performanceMetrics = true))
            val c = PostHogTelemetryClient(TelemetryBatchRingBuffer(dir), { prefs.get() }, "1.2.3")
            c.recordProxyHandoff(123.5, 2, true, 12.5)
            c.recordProxyHandoff(250.75, 3, false, 0.75)
            c.recordAppStartup(456.25, 78.5)
            c.recordUpdaterOutcome(true)
            c.recordUpdaterOutcome(false, "download_failed")
            val batch = payload(c.previewNextPayload())
            val events = batch.events()
            assertEquals(
                listOf("proxy_handoff", "proxy_handoff", "app_startup", "updater_outcome", "updater_outcome"),
                events.map { it.pr("event").content },
            )
            assertAnonymousBatch(events)
            val proxy = batch.eventProps(0)
            assertEquals("1.2.3", proxy.pr("app_release").content)
            assertEquals(JsonPrimitive(123.5) to JsonPrimitive(2), proxy["duration_ms"] to proxy["retry_count"])
            assertEquals(JsonPrimitive(true), proxy["success"])
            assertEquals(JsonPrimitive(12.5), proxy["gate_wait_ms"])
            assertEquals(
                setOf(
                    "\$process_person_profile",
                    "app",
                    "app_release",
                    "channel",
                    "schema",
                    "duration_ms",
                    "retry_count",
                    "success",
                    "\$geoip_disable",
                ),
                proxy.keys - "gate_wait_ms",
            )
            val failedProxy = batch.eventProps(1)
            assertEquals("1.2.3", failedProxy.pr("app_release").content)
            assertEquals(JsonPrimitive(250.75) to JsonPrimitive(3), failedProxy["duration_ms"] to failedProxy["retry_count"])
            assertEquals(JsonPrimitive(false), failedProxy["success"])
            assertEquals(JsonPrimitive(0.75), failedProxy["gate_wait_ms"])
            assertEquals(
                setOf(
                    "\$process_person_profile",
                    "app",
                    "app_release",
                    "channel",
                    "schema",
                    "duration_ms",
                    "retry_count",
                    "success",
                    "\$geoip_disable",
                ),
                failedProxy.keys - "gate_wait_ms",
            )
            val startup = batch.eventProps(2)
            assertEquals("1.2.3", startup.pr("app_release").content)
            assertEquals(JsonPrimitive(456.25) to JsonPrimitive(78.5), startup["total_ms"] to startup["db_open_ms"])
            assertEquals(
                setOf("\$process_person_profile", "app", "app_release", "channel", "schema", "total_ms", "db_open_ms", "\$geoip_disable"),
                startup.keys,
            )
            val okUpdater = batch.eventProps(3)
            assertEquals("1.2.3", okUpdater.pr("app_release").content)
            assertEquals(JsonPrimitive(true), okUpdater["success"])
            assertEquals(
                setOf("\$process_person_profile", "app", "app_release", "channel", "schema", "success", "\$geoip_disable"),
                okUpdater.keys,
            )
            val failedUpdater = batch.eventProps(4)
            assertEquals("1.2.3", failedUpdater.pr("app_release").content)
            assertEquals(JsonPrimitive(false), failedUpdater["success"])
            assertEquals("download_failed", failedUpdater.pr("error_category").content)
            assertEquals(
                setOf(
                    "\$process_person_profile",
                    "app",
                    "app_release",
                    "channel",
                    "schema",
                    "success",
                    "error_category",
                    "\$geoip_disable",
                ),
                failedUpdater.keys,
            )
        }

    @Test
    fun `proxy handoff app startup and updater events are dropped without consent and scrub updater errors`() =
        withDir { dir ->
            val prefs = AtomicReference(TelemetryPreferences(systemProfile = true))
            val c = PostHogTelemetryClient(TelemetryBatchRingBuffer(dir), { prefs.get() }, "1.2.3")
            c.recordProxyHandoff(123.5, 2, true)
            c.recordAppStartup(456.25, 78.5)
            c.recordUpdaterOutcome(false, "download_failed")
            assertEquals(emptyList(), payload(c.previewNextPayload()).events())
            // Events recorded without consent must not resurface after a later opt-in.
            prefs.set(TelemetryPreferences(performanceMetrics = true))
            assertEquals(emptyList(), payload(c.previewNextPayload()).events())

            val livePrefs = AtomicReference(TelemetryPreferences(performanceMetrics = true, systemProfile = true))
            val live = PostHogTelemetryClient(TelemetryBatchRingBuffer(File(dir, "live")), { livePrefs.get() }, "1.2.3")
            val secrets =
                listOf(
                    "C:\\Users\\alice\\updater.log",
                    "/Users/alice/Library/Caches/warlock/update.zip",
                    "--proxy http://UpdaterHost.invalid:8080",
                    "-H UpdaterHost.invalid",
                    "updates.internal",
                    "curl updates.internal",
                )
            secrets.forEach { live.recordUpdaterOutcome(false, it) }
            live.recordProxyHandoff(123.5, 2, true)
            live.recordAppStartup(456.25, 78.5)
            val payloadText = live.previewNextPayload()
            val events = payload(payloadText).events()
            assertEquals(secrets.size + 2, events.size)
            assertAnonymousBatch(events)
            val updater = events.filter { it.pr("event").content == "updater_outcome" }
            assertEquals(secrets.size, updater.size)
            updater.forEach { event ->
                assertEquals(
                    FILTERED_TEXT,
                    event
                        .getValue("properties")
                        .jsonObject
                        .pr("error_category")
                        .content,
                )
            }
            events.forEach { event ->
                val props = event.getValue("properties").jsonObject
                assertTrue(props.pr("os_name").content.isNotBlank() && props.pr("renderer").content.isNotBlank())
            }
            listOf("alice", "UpdaterHost", "C:\\Users", "update.zip", "updates.internal", "curl").forEach {
                assertFalse(payloadText.contains(it), "payload leaked $it")
            }

            livePrefs.set(TelemetryPreferences(performanceMetrics = true, systemProfile = false))
            payload(live.previewNextPayload()).events().forEach { event ->
                val props = event.getValue("properties").jsonObject
                assertFalse(props.containsKey("os_name") || props.containsKey("renderer"))
            }
            livePrefs.set(TelemetryPreferences(performanceMetrics = false, systemProfile = true))
            assertEquals(emptyList(), payload(live.previewNextPayload()).events())
        }

    @Test
    fun `session health includes scrollback depth bucket only when supplied`() =
        withDir { dir ->
            val prefs = AtomicReference(TelemetryPreferences(performanceMetrics = true))
            val c = PostHogTelemetryClient(TelemetryBatchRingBuffer(dir), { prefs.get() }, "1.2.3")
            c.recordSessionHealth(60.0, 16.0, 100, 256, 5, 1, 2, totalScrollbackLines = 20000)
            c.recordSessionHealth(60.0, 16.0, 100, 256, 5, 1, 2)
            val batch = payload(c.previewNextPayload())
            assertEquals("20k+", batch.eventProps(0).pr("scrollback_depth_bucket").content)
            assertFalse(batch.eventProps(1).containsKey("scrollback_depth_bucket"))
        }

    @Test
    fun `disabled performance telemetry performs zero CPU reads on construction or health recording`() =
        withDir { dir ->
            var sourceCalls = 0
            var cpuReads = 0
            var processReads = 0
            val source = FakeThreadCpuSource(longArrayOf(1), mapOf(1L to 100L), mapOf(1L to "AWT-EventQueue-0")) { cpuReads++ }
            val monitor =
                PerformanceMonitor(
                    processCpuReader = { 10.0.also { processReads++ } },
                    threadGroupCpu = ThreadGroupCpu({ source.also { sourceCalls++ } }),
                )
            monitor.setPerformanceTelemetry(null)
            runBlocking { monitor.recordSessionHealth(windowCount = 1, tabCount = 2) }
            assertEquals(Triple(0, 0, 0), Triple(sourceCalls, cpuReads, processReads))
            val c = PostHogTelemetryClient(TelemetryBatchRingBuffer(dir), { TelemetryPreferences(performanceMetrics = true) }, "9.9.9")
            monitor.setPerformanceTelemetry(c)
            assertEquals(1 to 0, sourceCalls to processReads)
            assertTrue(cpuReads > 0)
        }

    @Test
    fun `performance monitor forwards distinct CPU readings to session_health`() =
        withDir { dir ->
            val c = PostHogTelemetryClient(TelemetryBatchRingBuffer(dir), { TelemetryPreferences(performanceMetrics = true) }, "9.9.9")
            val cpu = mutableMapOf(1L to 100_000_000L, 2L to 50_000_000L, 3L to 10_000_000L)
            val names = mapOf(1L to "AWT-EventQueue-0", 2L to "GC Thread#0", 3L to "HttpClient-1-Worker-0")
            var nanos = 1_000_000_000L
            val sampler = ThreadGroupCpu({ FakeThreadCpuSource(longArrayOf(1, 2, 3), cpu, names) }, now = { nanos })
            val monitor = PerformanceMonitor(processCpuReader = { 37.5 }, threadGroupCpu = sampler)
            monitor.setPerformanceTelemetry(c)
            nanos += 2_000_000_000L
            cpu[1L] = cpu.getValue(1L) + 500_000_000L
            cpu[2L] = cpu.getValue(2L) + 250_000_000L
            cpu[3L] = cpu.getValue(3L) + 50_000_000L
            runBlocking { monitor.recordSessionHealth(windowCount = 1, tabCount = 2) }
            val props = payload(c.previewNextPayload()).props()
            assertEquals(JsonPrimitive(37.5), props["process_cpu_pct"])
            assertEquals(JsonPrimitive(25.0), props["ui_thread_cpu_pct"])
            assertEquals(JsonPrimitive(12.5), props["gc_thread_cpu_pct"])
            assertEquals(JsonPrimitive(2.5), props["network_thread_cpu_pct"])
        }

    @Test
    fun `performance monitor forwards finite memory readings and omits throwing ones`() =
        withDir { dir ->
            val c = client(dir, TelemetryPreferences(performanceMetrics = true))
            var fail = false
            val direct = { if (fail) error("x") else 3.75 }
            val m =
                PerformanceMonitor(
                    postGcLiveReader = { 42.5 },
                    offHeapReader = { 100.25 },
                    directBufferReader = direct,
                    privateBytesReader = { if (fail) error("x") else 55.5 },
                )
            m.setPerformanceTelemetry(c)
            runBlocking { m.recordSessionHealth(1, 2) }
            WindowFrameTelemetry.record(WindowFrameTiming("main").apply { lineCount = 100 }, 19.0)
            fail = true
            runBlocking { m.recordSessionHealth(1, 2) }
            // #271: the drain now feeds the app-wide aggregate; it leaves at the flush.
            c.flushWindowFrameMetrics()
            val b = payload(c.previewNextPayload())
            assertEquals(JsonPrimitive(42.5) to JsonPrimitive(100.25), b.eventProps(0)["post_gc_live_mb"] to b.eventProps(0)["off_heap_mb"])
            assertEquals(JsonPrimitive(3.75), b.eventProps(0)["direct_buffer_mb"])
            assertEquals(JsonPrimitive(55.5), b.eventProps(0)["private_bytes_mb"])
            assertTrue((b.eventProps(0)["thread_count"] as JsonPrimitive).let { !it.isString && it.content.toInt() >= 1 })
            assertEquals(JsonPrimitive(42.5) to JsonPrimitive(100.25), b.eventProps(1)["post_gc_live_mb"] to b.eventProps(1)["off_heap_mb"])
            assertFalse(b.eventProps(1).containsKey("direct_buffer_mb"))
            assertFalse(b.eventProps(1).containsKey("private_bytes_mb"))
            val windowRow = ((b.eventProps(2).getValue("windows") as JsonArray).single().jsonObject)
            assertEquals("main" to "19.0", windowRow.pr("window_kind").content to windowRow.pr("frame_p95_ms").content)
            m.setPerformanceTelemetry(null)
        }

    @Test
    fun `cancelling a stalled footprint probe reaps its process and reader before sampling completes`() =
        withDir { dir ->
            val probe = StalledFootprintProcess()
            val m = PerformanceMonitor(privateBytesReader = { readMacosFootprintOutput({ probe })?.let(::parseMacosPrivateBytesMb) })
            m.setPerformanceTelemetry(client(dir, TelemetryPreferences(performanceMetrics = true)))
            runBlocking {
                val job = launch(Dispatchers.Default) { m.recordSessionHealth(1, 2) }
                try {
                    assertTrue(probe.entered.await(5, TimeUnit.SECONDS) && probe.reading.await(5, TimeUnit.SECONDS))
                    val reader = checkNotNull(probe.readerThread.get()).also { assertTrue(it.isAlive) }
                    withTimeout(2_000) { job.cancelAndJoin() }
                    assertTrue(probe.reaped.get() && !probe.isAlive && !reader.isAlive)
                } finally {
                    probe.destroyForcibly()
                    runCatching { probe.inputStream.close() }.let {}
                    runCatching { withTimeout(5_000) { job.cancelAndJoin() } }.let {}
                    m.setPerformanceTelemetry(null)
                }
            }
            val failed = StalledFootprintProcess()
            assertEquals(null, readMacosFootprintOutput({ failed }, { throw OutOfMemoryError("no thread") }))
            assertTrue(failed.reaped.get() && !failed.isAlive && failed.closed.count == 0L)
        }

    private fun runGatedHealthCycle(
        client: PostHogTelemetryClient,
        setup: (PerformanceMonitor) -> Unit = { it.setPerformanceTelemetry(client) },
        onOffHeap: (PerformanceMonitor) -> Unit,
        onDirect: ((PerformanceMonitor, () -> Unit) -> Unit)? = null,
        beforeRetry: () -> Unit = {},
    ): JsonObject {
        val started = CountDownLatch(1)
        val offGate = CountDownLatch(1)
        val directEntered = CountDownLatch(1)
        val directGate = CountDownLatch(1)
        val readerThread = AtomicReference<Thread?>()
        var offCalls = 0
        var directCalls = 0
        var gc = GcTotals(1, 100)
        val cpu = mutableMapOf(1L to 100_000_000L)
        var nanos = 1_000_000_000L
        val src = FakeThreadCpuSource(longArrayOf(1), cpu, mapOf(1L to "AWT-EventQueue-0"))

        fun rO(): Double {
            if (++offCalls > 1) return 21.5
            readerThread.set(Thread.currentThread())
            started.countDown()
            offGate.await(30, TimeUnit.SECONDS)
            return 12.5
        }

        fun rD(): Double? {
            if (onDirect != null && ++directCalls == 1) directEntered.countDown().also { directGate.await(30, TimeUnit.SECONDS) }
            return null
        }

        val tgc = ThreadGroupCpu({ src }, now = { nanos })
        val m = PerformanceMonitor(gcReader = { gc }, threadGroupCpu = tgc, offHeapReader = ::rO, directBufferReader = ::rD)
        setup(m)
        val beforeCount = payload(client.previewNextPayload()).events().size
        val caller = AtomicReference<Thread?>()
        var frameWorker: Thread? = null
        val worker = thread { caller.set(Thread.currentThread()).also { runBlocking { m.recordSessionHealth(1, 2) } } }
        try {
            assertTrue(started.await(5, TimeUnit.SECONDS) && readerThread.get() !== caller.get())
            val frameDone = CountDownLatch(1)
            frameWorker = thread { m.recordFrameNanos(1_000_000L).also { frameDone.countDown() } }
            assertTrue(frameDone.await(5, TimeUnit.SECONDS))
            onOffHeap(m)
            offGate.countDown()
            if (onDirect != null) {
                assertTrue(directEntered.await(5, TimeUnit.SECONDS))
                onDirect(m) {
                    gc = GcTotals(2, 150)
                    nanos += 2_000_000_000L
                    cpu[1L] = cpu.getValue(1L) + 500_000_000L
                }
            }
        } finally {
            offGate.countDown()
            directGate.countDown()
            frameWorker?.join(5_000)
            worker.join(5_000)
        }
        assertFalse(frameWorker.isAlive)
        assertFalse(worker.isAlive)
        assertEquals(beforeCount, payload(client.previewNextPayload()).events().size)
        beforeRetry()
        runBlocking { m.recordSessionHealth(1, 2) }
        return payload(client.previewNextPayload()).eventProps(beforeCount)
    }

    @Test
    fun `memory sampling runs off frame lock and rejects opt-out across reattach preserving baselines`() =
        withDir { dir ->
            val prefs = AtomicReference(TelemetryPreferences(performanceMetrics = true))

            fun opt(on: Boolean) = prefs.set(TelemetryPreferences(performanceMetrics = on))
            val c = PostHogTelemetryClient(TelemetryBatchRingBuffer(dir), { prefs.get() }, "9.9.9")
            val p1 = runGatedHealthCycle(c, onOffHeap = { opt(false) }, beforeRetry = { opt(true) })
            assertEquals(JsonPrimitive(21.5), p1["off_heap_mb"])
            val p2 =
                runGatedHealthCycle(
                    c,
                    onOffHeap = { m -> opt(false).also { m.setPerformanceTelemetry(null) } },
                    onDirect = { m, adv -> opt(true).also { m.setPerformanceTelemetry(c) }.also { adv() } },
                )
            assertEquals(JsonPrimitive(21.5), p2["off_heap_mb"])
            assertEquals(JsonPrimitive(50L) to JsonPrimitive(25.0), p2["gc_delta_time_ms"] to p2["ui_thread_cpu_pct"])
        }

    @OptIn(ExperimentalTestApi::class)
    @Test
    fun `sample spanning opt-out and re-enable is rejected while observer is paused`() =
        runComposeUiTest {
            mainClock.autoAdvance = false
            withDir { dir ->
                val s = TelemetryPreferencesStore(dir).apply { update { it.copy(performanceMetrics = true) } }
                val b = TelemetryBatchRingBuffer(File(dir, "b"))
                val r = s::performanceConsentRevision
                val c = PostHogTelemetryClient(b, { s.preferences.value }, "9.9.9", preferenceLock = s.lock, preferenceRevision = r)
                val props =
                    runGatedHealthCycle(
                        c,
                        setup = { m ->
                            setContent { TelemetrySessionEffects(TelemetryServices(s, b, c), m) { 1 to 2 } }.also { waitForIdle() }
                        },
                        onOffHeap = { s.update { it.copy(performanceMetrics = false) } },
                        onDirect = { _, adv -> adv().also { s.update { it.copy(performanceMetrics = true) } }.also { waitForIdle() } },
                    )
                assertEquals(JsonPrimitive(21.5) to JsonPrimitive(0L), props["off_heap_mb"] to props["gc_delta_time_ms"])
                assertFalse(props.containsKey("ui_thread_cpu_pct"))
            }
        }

    @Test
    fun `health event opted out and re-enabled during property construction is rejected`() =
        withDir { dir ->
            val store =
                TelemetryPreferencesStore(dir).apply {
                    update { TelemetryPreferences(performanceMetrics = true, systemProfile = true) }
                }
            val started = CountDownLatch(1)
            val release = CountDownLatch(1)
            val pause = AtomicBoolean(true)
            val c =
                PostHogTelemetryClient(
                    TelemetryBatchRingBuffer(File(dir, "b")),
                    { store.preferences.value },
                    "9.9.9",
                    preferenceLock = store.lock,
                    preferenceRevision = store::performanceConsentRevision,
                    renderer = {
                        if (pause.compareAndSet(true, false)) {
                            started.countDown()
                            assertTrue(release.await(30, TimeUnit.SECONDS))
                        }
                        "metal"
                    },
                )
            val rev = c.performanceConsentRevision()!!
            val worker = thread { c.recordSessionHealth(60.0, 16.0, 100, 256, 5, 1, 2, postGcLiveMb = 42.5, expectedConsentRevision = rev) }
            try {
                assertTrue(started.await(5, TimeUnit.SECONDS))
                store.update { it.copy(performanceMetrics = false) }
                store.update { it.copy(performanceMetrics = true) }
            } finally {
                release.countDown()
                worker.join(5_000)
            }
            assertFalse(worker.isAlive)
            assertEquals(emptyList(), payload(c.previewNextPayload()).events())
            c.recordSessionHealth(
                60.0,
                16.0,
                100,
                256,
                5,
                1,
                2,
                postGcLiveMb = 55.0,
                expectedConsentRevision = c.performanceConsentRevision(),
            )
            assertEquals(JsonPrimitive(55.0), payload(c.previewNextPayload()).props()["post_gc_live_mb"])
        }

    @Test
    fun `frame recording does not block on preference lock or health admission`() =
        withDir { dir ->
            val store =
                TelemetryPreferencesStore(dir).apply {
                    update { TelemetryPreferences(performanceMetrics = true, systemProfile = true) }
                }
            val prefLocked = CountDownLatch(1)
            val releasePref = CountDownLatch(1)
            val building = CountDownLatch(1)
            val releaseBuild = CountDownLatch(1)
            val pauseBuild = AtomicBoolean(true)
            val c =
                PostHogTelemetryClient(
                    TelemetryBatchRingBuffer(File(dir, "b")),
                    { store.preferences.value },
                    "9.9.9",
                    preferenceLock = store.lock,
                    preferenceRevision = store::performanceConsentRevision,
                    renderer = {
                        if (pauseBuild.compareAndSet(true, false)) {
                            building.countDown()
                            assertTrue(releaseBuild.await(30, TimeUnit.SECONDS))
                        }
                        "metal"
                    },
                )
            val m = PerformanceMonitor(offHeapReader = { 10.0 }, directBufferReader = { 2.0 }).apply { setPerformanceTelemetry(c) }
            val holder = thread { store.update { prefLocked.countDown().also { releasePref.await(30, TimeUnit.SECONDS) }.let { _ -> it } } }
            var healthWorker: Thread? = null
            var frame1: Thread? = null
            var frame2: Thread? = null
            try {
                assertTrue(prefLocked.await(5, TimeUnit.SECONDS))
                healthWorker = thread { runBlocking { m.recordSessionHealth(1, 2) } }
                val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
                while (healthWorker.state != Thread.State.BLOCKED && System.nanoTime() < deadline) Thread.sleep(5)
                assertEquals(Thread.State.BLOCKED, healthWorker.state)
                val f1Done = CountDownLatch(1)
                frame1 = thread { m.recordFrameNanos(1_000_000L).also { f1Done.countDown() } }
                assertTrue(f1Done.await(5, TimeUnit.SECONDS))
                releasePref.countDown()
                assertTrue(building.await(5, TimeUnit.SECONDS))
                val f2Done = CountDownLatch(1)
                frame2 = thread { m.recordFrameNanos(1_000_000L).also { f2Done.countDown() } }
                assertTrue(f2Done.await(5, TimeUnit.SECONDS))
            } finally {
                releasePref.countDown()
                releaseBuild.countDown()
                frame1?.join(5_000)
                frame2?.join(5_000)
                healthWorker?.join(5_000)
                holder.join(5_000)
            }
            assertFalse(holder.isAlive || healthWorker.isAlive || frame1.isAlive || frame2.isAlive)
            assertEquals(1, payload(c.previewNextPayload()).events().size)
        }

    @Test
    fun `revoking performance metrics stops CPU reads while the monitor still holds the client`() =
        withDir { dir ->
            val prefs = AtomicReference(TelemetryPreferences(performanceMetrics = true))
            val c = PostHogTelemetryClient(TelemetryBatchRingBuffer(dir), { prefs.get() }, "9.9.9")
            var sourceCalls = 0
            var cpuReads = 0
            var processReads = 0
            val cpu = mutableMapOf(1L to 100_000_000L)
            val source = FakeThreadCpuSource(longArrayOf(1), cpu, mapOf(1L to "AWT-EventQueue-0")) { cpuReads++ }
            var nanos = 1_000_000_000L
            val monitor =
                PerformanceMonitor(
                    processCpuReader = { 37.5.also { processReads++ } },
                    threadGroupCpu = ThreadGroupCpu({ source.also { sourceCalls++ } }, now = { nanos }),
                )
            monitor.setPerformanceTelemetry(c)
            val primed = Triple(sourceCalls, cpuReads, processReads)
            assertTrue(cpuReads > 0, "attaching the client should prime the CPU baseline")

            // Opt out without detaching the client, as between the store write and the Compose observer.
            prefs.set(TelemetryPreferences(performanceMetrics = false))
            runBlocking { monitor.recordSessionHealth(windowCount = 1, tabCount = 2) }
            assertEquals(primed, Triple(sourceCalls, cpuReads, processReads), "CPU was read after revoking the preference")
            assertEquals(emptyList(), payload(c.previewNextPayload()).events())

            // Re-enabling records fresh intervals without reporting CPU used while opted out.
            prefs.set(TelemetryPreferences(performanceMetrics = true))
            runBlocking { monitor.recordSessionHealth(windowCount = 1, tabCount = 2) } // primes again after invalidation
            nanos += 2_000_000_000L
            cpu[1L] = cpu.getValue(1L) + 500_000_000L
            runBlocking { monitor.recordSessionHealth(windowCount = 1, tabCount = 2) }
            val last = payload(c.previewNextPayload()).events().last().let { it.getValue("properties").jsonObject }
            assertEquals(JsonPrimitive(37.5), last["process_cpu_pct"])
            assertEquals(JsonPrimitive(25.0), last["ui_thread_cpu_pct"])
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
            c.flushInteractionSummary()
            val events = payload(c.previewNextPayload()).events()
            assertEquals(1, events.size)
            assertAnonymousBatch(events)
            val firstProps = events.first().getValue("properties").jsonObject
            assertFalse(firstProps.containsKey("os_name") || firstProps.containsKey("renderer"))
            assertTrue(c.previewNextPayload().contains("\n"))
            val profiled = client(dir, on.copy(systemProfile = true))
            profiled.recordInteraction("story_page_scroll", 2.0)
            profiled.flushInteractionSummary()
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
            scrub.flushInteractionSummary()
            val interaction = payload(scrub.previewNextPayload()).props()
            assertEquals(FILTERED_TEXT, ((interaction.getValue("interactions") as JsonArray).single().jsonObject).pr("name").content)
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
            c.flushInteractionSummary()
            runBlocking { c.flushAsync().join() }
            assertEquals("https://example.test/batch/", sent.single().first)
            val uploaded = payload(String(GZIPInputStream(ByteArrayInputStream(sent.single().second)).readAllBytes()))
            assertEquals(POSTHOG_API_KEY, uploaded.pr("api_key").content)
            assertEquals(uploaded.events().map { it - "distinct_id" }, payload(buffer.read(buffer.list().single())).events())
            assertEquals(emptyList(), payload(c.previewNextPayload()).events())
            fail = true
            c.recordInteraction("story_page_scroll", 5.0)
            c.flushInteractionSummary()
            runBlocking { c.flushAsync().join() }
            assertEquals(1, sent.size)
            assertEquals(2, buffer.list().size)
            assertEquals(emptyList(), payload(c.previewNextPayload()).events())
            fail = false
            c.recordInteraction("story_page_scroll", 6.0)
            c.flushInteractionSummary()
            runBlocking { c.flushAsync().join() }
            assertEquals(1, sent.size)
            assertEquals(3, buffer.list().size)
            val falseClient = client(File(dir, "false"), on, { _, _ -> false })
            falseClient.recordInteraction("story_page_scroll", 1.0)
            falseClient.flushInteractionSummary()
            runBlocking { falseClient.flushAsync().join() }
            assertEquals(emptyList(), payload(falseClient.previewNextPayload()).events())
            assertEquals(1, TelemetryBatchRingBuffer(File(dir, "false")).list().size)
            val httpBuffer = TelemetryBatchRingBuffer(File(dir, "http"))
            val insecure = client(dir, on, transport, host = "http://insecure.example.test", buffer = httpBuffer)
            insecure.recordInteraction("story_page_scroll", 4.0)
            insecure.flushInteractionSummary()
            runBlocking { insecure.flushAsync().join() }
            assertEquals(1, sent.size)
            assertEquals(emptyList(), httpBuffer.list())
            assertEquals(1, payload(insecure.previewNextPayload()).events().size)
        }

    @Test
    fun `transport cancellation while flush scope stays active does not trigger failure backoff`() =
        withDir { dir ->
            val sent = mutableListOf<String>()
            var cancelTransport = true
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
            try {
                val c =
                    client(
                        dir,
                        on,
                        { _, body ->
                            if (cancelTransport) throw CancellationException("transport cancelled")
                            sent += String(GZIPInputStream(ByteArrayInputStream(body)).readAllBytes())
                            true
                        },
                        scope = scope,
                    )
                c.recordInteraction("story_page_scroll", 1.0)
                c.flushInteractionSummary()
                val firstFlush = c.flushAsync()
                runBlocking { withTimeout(5_000) { firstFlush.join() } }
                assertTrue(firstFlush.isCancelled)
                assertTrue(scope.isActive)
                assertEquals(emptyList(), sent)

                cancelTransport = false
                c.recordInteraction("story_page_scroll", 2.0)
                c.flushInteractionSummary()
                val secondFlush = c.flushAsync()
                runBlocking { withTimeout(5_000) { secondFlush.join() } }
                assertFalse(secondFlush.isCancelled)
                assertEquals(1, sent.size)
                val row = (payload(sent.single()).props().getValue("interactions") as JsonArray).single().jsonObject
                assertEquals(JsonPrimitive(2.0), row["avg_ms"])
            } finally {
                scope.cancel()
            }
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
                ioClient.flushInteractionSummary()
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
                cancelledClient.flushInteractionSummary()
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
            c.flushInteractionSummary()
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
                gatedClient.flushInteractionSummary()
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
            c.flushInteractionSummary()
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
            c.flushInteractionSummary()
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
            state.set(TelemetryPreferences(performanceMetrics = true))
            c.recordSessionStart("jvm", 192)
            c.recordSessionEnd(cleanExit = true)
            assertEquals(emptyList(), eventNames(c))
            state.set(TelemetryPreferences(performanceMetrics = true, systemProfile = true))
            c.recordConnectionOutcome("local_proxy", false, true, null, 12.5)
            c.recordSessionStart("native", 288)
            c.recordSessionEnd(cleanExit = true)
            assertEquals(listOf("connection_outcome", "app_session_start", "app_session_end"), eventNames(c))
            state.set(TelemetryPreferences(performanceMetrics = true, systemProfile = false))
            assertEquals(listOf("connection_outcome"), eventNames(c))
            state.set(TelemetryPreferences(performanceMetrics = false, systemProfile = true))
            assertEquals(listOf("app_session_start", "app_session_end"), eventNames(c))
        }

    @Test
    fun `connection outcome and session lifecycle carry scrubbed fields with no PII`() =
        withDir { dir ->
            val prefs = AtomicReference(TelemetryPreferences(performanceMetrics = true, systemProfile = true))
            val hostname = "HostProbe-7f3a.invalid"
            val character = "CharNameProbe"
            val path = "C:\\Users\\alice\\$character\\session.log"
            val buffer = TelemetryBatchRingBuffer(dir)
            val c =
                PostHogTelemetryClient(buffer, { prefs.get() }, path, renderer = { hostname }, osName = { hostname }, arch = { hostname })
            val pii = listOf(hostname, character, "session.log")
            pii.forEach { c.recordConnectionOutcome(it, true, false, "timeout", 1.0) }
            assertEquals(emptyList(), payload(c.previewNextPayload()).events())
            c.recordConnectionOutcome("direct", true, false, hostname, 42.5)
            c.recordConnectionOutcome("local_proxy", false, true, null, 12.5)
            pii.forEach { c.recordConnectionOutcome("local_proxy", false, false, it, 3.0) }
            c.recordSessionStart("/Users/alice/$character/jvm", 192)
            c.recordSessionEnd(cleanExit = false)
            val payloadText = c.previewNextPayload()
            val events = payload(payloadText).events()
            assertEquals(2 + pii.size + 2, events.size)
            assertAnonymousBatch(events)
            val outcomes = events.filter { it.pr("event").content == "connection_outcome" }
            val first = outcomes.first().getValue("properties").jsonObject
            val firstKeys =
                setOf("\$process_person_profile", "app", "app_release", "channel", "schema", "mode", "sge_secure", "success") +
                    setOf("error_category", "connect_ms", "\$geoip_disable")
            assertEquals(firstKeys, first.keys)
            assertEquals("direct" to "unknown", first.pr("mode").content to first.pr("error_category").content)
            assertEquals(FILTERED_TEXT, first.pr("app_release").content)
            assertEquals(JsonPrimitive(true) to JsonPrimitive(false), first["sge_secure"] to first["success"])
            assertEquals(JsonPrimitive(42.5), first["connect_ms"])
            val second = outcomes[1].getValue("properties").jsonObject
            assertEquals("local_proxy", second.pr("mode").content)
            assertFalse(second.containsKey("error_category"))
            outcomes.drop(2).forEach { event ->
                val props = event.getValue("properties").jsonObject
                assertEquals("local_proxy" to "unknown", props.pr("mode").content to props.pr("error_category").content)
            }
            val start = events.single { it.pr("event").content == "app_session_start" }.getValue("properties").jsonObject
            val startKeys =
                setOf(
                    "\$process_person_profile",
                    "app",
                    "app_release",
                    "channel",
                    "schema",
                    "os_name",
                    "arch",
                    "renderer",
                    "runtime",
                    "display_dpi",
                    "\$geoip_disable",
                )
            assertEquals(startKeys, start.keys)
            assertEquals("unknown", start.pr("runtime").content)
            assertEquals(JsonPrimitive(192), start["display_dpi"])
            assertEquals(listOf("unknown", "unknown", "unknown"), listOf("os_name", "arch", "renderer").map { start.pr(it).content })
            val end = events.single { it.pr("event").content == "app_session_end" }.getValue("properties").jsonObject
            assertEquals(
                setOf("\$process_person_profile", "app", "app_release", "channel", "schema", "clean_exit", "\$geoip_disable"),
                end.keys,
            )
            assertEquals(FILTERED_TEXT, end.pr("app_release").content)
            assertEquals(JsonPrimitive(false), end["clean_exit"])
            listOf(hostname, character, "alice", "session.log").forEach { assertFalse(payloadText.contains(it), "payload leaked $it") }
            assertFalse(payloadText.contains("C:\\Users"), "payload leaked path")
        }

    @OptIn(ExperimentalTestApi::class)
    @Test
    fun `startup session wiring emits one start event with the window renderer and scale`() =
        withDir { dir ->
            val prefs = AtomicReference(TelemetryPreferences(systemProfile = true))
            val activeRenderer = AtomicReference("unknown")
            val recorded = AtomicBoolean(false)
            val c = PostHogTelemetryClient(TelemetryBatchRingBuffer(dir), { prefs.get() }, "1.2.3", renderer = { activeRenderer.get() })
            val windowScale = 1.5f
            val expectedDpi = displayDpiFromScale(windowScale, System.getProperty("os.name"))
            // A window on a scaled display differs from the primary monitor's scale.
            assertTrue(expectedDpi != displayDpiFromScale(1f, System.getProperty("os.name")))
            val sampled = AtomicBoolean(false)
            val providerDisposed = AtomicBoolean(false)
            val contentMounted = AtomicBoolean(false)
            runComposeUiTest {
                setContent {
                    contentMounted.set(true)
                    DisposableEffect(Unit) { onDispose { contentMounted.set(false) } }
                    StartupSessionEffect(
                        activeRenderer,
                        recorded,
                        c,
                        backendProvider = {
                            DisposableEffect(Unit) { onDispose { providerDisposed.set(true) } }
                            TaoRenderBackend.METAL
                        },
                        scaleFactorProvider = { windowScale },
                    ) { sampled.set(true) }
                }
                waitForIdle()
                // The GPU provider must be disposed while the startup window is still mounted, not
                // only when the window closes and tears down this composition.
                assertTrue(contentMounted.get())
                assertTrue(providerDisposed.get())
                assertTrue(sampled.get())
            }
            assertEquals("metal", activeRenderer.get())
            val events = payload(c.previewNextPayload()).events()
            assertEquals(listOf("app_session_start"), events.map { it.pr("event").content })
            val start = events.single().getValue("properties").jsonObject
            assertEquals("metal", start.pr("renderer").content)
            assertEquals(JsonPrimitive(expectedDpi), start["display_dpi"])
        }

    @OptIn(ExperimentalTestApi::class)
    @Test
    fun `app startup, callbacks, and restart flush respect readiness and opt-out`() =
        withDir { dir ->
            val prefs = AtomicReference(TelemetryPreferences(performanceMetrics = true))
            val uploaded = AtomicReference<String?>(null)
            val live =
                PostHogTelemetryClient(
                    TelemetryBatchRingBuffer(dir),
                    { prefs.get() },
                    "1.2.3",
                    transport = { _, b -> uploaded.set(String(GZIPInputStream(ByteArrayInputStream(b)).readAllBytes())).let { true } },
                )
            val backend = mutableStateOf<TaoRenderBackend?>(null)
            val recorded = AtomicBoolean(false)
            val sessionRecorded = AtomicBoolean(false)
            runComposeUiTest {
                setContent {
                    repeat(2) {
                        StartupSessionEffect(AtomicReference("unknown"), sessionRecorded, live, { backend.value }, { 1f }) {
                            recordAppStartup(1_000_000_000L, 42.5, recorded, live) { 1_250_000_000L }
                        }
                    }
                }
                waitForIdle()
                assertEquals(emptyList(), eventNames(live))
                runOnIdle { backend.value = TaoRenderBackend.METAL }
                waitForIdle()
            }
            reportUpdaterCheckOutcome(UpdateResult.NotAvailable, true, live::recordUpdaterOutcome)
            reportUpdaterCheckOutcome(UpdateResult.Error(NetworkException("HTTP 503", null)), true, live::recordUpdaterOutcome)
            live.recordProxyHandoff(123.5, 2, true)
            live.recordProxyHandoff(250.75, 3, false)
            runBlocking { live.flushBeforeRestart() }
            val events = payload(checkNotNull(uploaded.get())).events()
            val expectedNames = listOf("app_startup", "updater_outcome", "updater_outcome", "proxy_handoff", "proxy_handoff")
            assertEquals(expectedNames, events.map { it.pr("event").content })
            val props = events.map { it.getValue("properties").jsonObject }
            assertEquals(JsonPrimitive(250.0) to JsonPrimitive(42.5), props[0]["total_ms"] to props[0]["db_open_ms"])
            assertEquals(listOf(true, false, true, false).map(::JsonPrimitive), props.drop(1).map { it["success"] })
            assertEquals("http", props[2].pr("error_category").content)

            prefs.set(TelemetryPreferences())
            recordAppStartup(1_000_000_000L, 42.5, AtomicBoolean(false), live) { 1_250_000_000L }
            reportUpdaterCheckOutcome(UpdateResult.NotAvailable, true, live::recordUpdaterOutcome)
            live.recordProxyHandoff(123.5, 2, true)
            prefs.set(TelemetryPreferences(performanceMetrics = true))
            assertEquals(emptyList(), eventNames(live))
        }

    @Test
    fun `flushBeforeRestart runs off the UI dispatcher and bounds wait when local save blocks`() =
        withDir { dir ->
            val uiDispatcher = Executors.newSingleThreadExecutor { Thread(it, "fake-ui") }.asCoroutineDispatcher()
            val uiScope = CoroutineScope(uiDispatcher)
            val savingStarted = CountDownLatch(1)
            val releaseSave = CountDownLatch(1)
            val saveThread = AtomicReference("")
            val pausedDir =
                object : File(dir.path) {
                    override fun listFiles(): Array<File>? {
                        saveThread.set(Thread.currentThread().name)
                        savingStarted.countDown()
                        releaseSave.await(10, TimeUnit.SECONDS)
                        return super.listFiles()
                    }
                }
            val c = client(pausedDir, TelemetryPreferences(performanceMetrics = true))
            try {
                c.recordUpdaterOutcome(true)
                val flushJob = uiScope.launch { c.flushBeforeRestart(timeoutMs = 100L) }
                assertTrue(savingStarted.await(5, TimeUnit.SECONDS) && !saveThread.get().contains("fake-ui"))
                runBlocking { withTimeout(2_000) { withContext(uiDispatcher) {}.also { flushJob.join() } } }
                assertEquals(1L, releaseSave.count)
            } finally {
                releaseSave.countDown()
                c.shutdown()
                uiScope.cancel()
                uiDispatcher.close()
            }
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
            // #269: a dev version sends nothing at all, whatever the settings say.
            val dev = PostHogTelemetryClient(TelemetryBatchRingBuffer(File(dir, "dev")), { prefs.get() }, "0.0.0-dev")
            dev.recordSessionStart("jvm", 96)
            dev.recordSessionEnd(cleanExit = true)
            assertEquals(emptyList(), payload(dev.previewNextPayload()).events())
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
                            registerTelemetryCleanups(TelemetryServices(prefs, batches, c), monitor, { 0 to 0 }, cleanups, cleanExit = exit)
                            if (throwDuringStartup) throw IllegalStateException("startup failed")
                        }
                    }
                assertEquals(throwDuringStartup, outcome.isFailure)
                val end = payload(checkNotNull(uploaded.get())).events().single { it.pr("event").content == "app_session_end" }
                return end.getValue("properties").jsonObject["clean_exit"] as JsonPrimitive
            }
            assertEquals(JsonPrimitive(false), cleanExit(true))
            assertEquals(JsonPrimitive(true), cleanExit(false))

            for (optedIn in listOf(true, false)) {
                val sub = File(dir, "crash-$optedIn").apply { mkdirs() }
                val (crashes, ends, err) = Triple(AtomicReference(0), AtomicReference(0), IllegalStateException("main boom"))
                var firstCleanup: Boolean? = null
                var caught: Throwable? = null
                val onCrash = { crashes.getAndUpdate { it + 1 }.let { true } }
                val onTel = { _: String -> ends.getAndUpdate { it + 1 }.let { true } }
                withCrashEnv(sub, optedIn, onCrash = onCrash, onTel = onTel) { g, _, _, cs ->
                    thread {
                        runCatching {
                            runWithDesktopCleanups(onUncaught = g::handle) { runCs, _ ->
                                runCs += { firstCleanup = ends.get() > 0 }
                                runCs += cs
                                throw err
                            }
                        }.onFailure { caught = it }.getOrThrow()
                    }.join(5_000)
                }
                assertSame(err, caught)
                assertEquals(if (optedIn) (1 to 1) to true else (0 to 0) to false, (crashes.get() to ends.get()) to firstCleanup)
            }
        }

    private fun gunzip(bytes: ByteArray) = String(GZIPInputStream(bytes.inputStream()).readAllBytes())

    private fun withCrashEnv(
        dir: File,
        optedIn: Boolean = true,
        batchDir: File = dir,
        monitor: PerformanceMonitor? = null,
        exec: java.util.concurrent.ExecutorService? = null,
        onSave: (() -> Unit)? = null,
        onCrash: () -> Boolean = { true },
        onTel: (String) -> Boolean = { true },
        block: (DesktopCrashGuard, CrashReporting, TelemetryBatchRingBuffer, MutableList<() -> Unit>) -> Unit,
    ) {
        val p = TelemetryPreferencesStore(dir)
        if (optedIn) p.update { it.copy(systemProfile = true, performanceMetrics = monitor != null) }
        val b = TelemetryBatchRingBuffer(batchDir)
        val c = client(batchDir, p.preferences.value, { _, body -> onTel(gunzip(body)) }, buffer = b)
        val mon = monitor ?: PerformanceMonitor()
        if (monitor != null) applyTelemetryPreferences(p.preferences.value, c, mon)
        val s = SentryCrashReporter("d", "1", true, installHandler = false) { _, _ -> onCrash() }
        val r = CrashReporting(dir.path, dir.path, SystemFileSystem, s, exec?.asCoroutineDispatcher() ?: Dispatchers.Unconfined)
        r.setConsent(optedIn)
        if (onSave != null) s.start { _, _ -> onSave() }
        val cs = mutableListOf<() -> Unit>()
        val g = DesktopCrashGuard(reportCrash = if (onSave != null) s::report else r::reportCrash)
        g.endSession = registerTelemetryCleanups(TelemetryServices(p, b, c), mon, { 0 to 0 }, cs, g) { true }
        g.start()
        try {
            block(g, r, b, cs)
        } finally {
            g.stop()
        }
    }

    @Test
    fun `background crash during consent change cannot upload`() =
        withDir { dir ->
            val (gate, w, n) = Triple(CountDownLatch(1), Executors.newSingleThreadExecutor(), AtomicReference(0))
            withCrashEnv(dir, exec = w, onCrash = { n.getAndUpdate { it + 1 }.let { true } }) { g, r, _, _ ->
                w.submit {}.get(5, TimeUnit.SECONDS)
                w.submit { gate.await() }
                try {
                    r.setConsent(false)
                    thread { throw IllegalStateException("background boom") }.join(5_000)
                    assertTrue(n.get() == 0 && Thread.getDefaultUncaughtExceptionHandler() === g)
                    r.setConsent(true).also { gate.countDown() }.also { w.submit {}.get(5, TimeUnit.SECONDS) }
                    thread { throw IllegalStateException("after opt in") }.join(5_000)
                    assertEquals(1, n.get())
                } finally {
                    w.shutdownNow().also { gate.countDown() }
                }
            }
        }

    @Test
    fun `main cleanup waits for background crash including during health sample`() =
        withDir { dir ->
            val (entered, gate, uploaded) = Triple(CountDownLatch(1), CountDownLatch(1), AtomicReference<String?>(null))
            val onCrash = { entered.countDown().also { gate.await(5, TimeUnit.SECONDS) }.let { true } }
            withCrashEnv(File(dir, "a").apply { mkdirs() }, onCrash = onCrash, onTel = { uploaded.set(it).let { true } }) { _, _, _, cs ->
                try {
                    val crashed = thread { throw IllegalStateException("background boom") }
                    assertTrue(entered.await(5, TimeUnit.SECONDS))
                    val exit = thread { cs.single()() }
                    assertTrue(exit.apply { join(200) }.isAlive && uploaded.get() == null)
                    gate.countDown()
                    listOf(exit, crashed).forEach { it.join(5_000) }
                    assertTrue(checkNotNull(uploaded.get()).contains("\"clean_exit\":false"))
                } finally {
                    gate.countDown()
                }
            }
            val (sampled, sampleGate, healthUp) = Triple(CountDownLatch(1), CountDownLatch(1), AtomicReference<String?>(null))
            val monitor =
                PerformanceMonitor(postGcLiveReader = { sampled.countDown().also { sampleGate.await(5, TimeUnit.SECONDS) }.let { null } })
            withCrashEnv(File(dir, "b").apply { mkdirs() }, monitor = monitor, onTel = { healthUp.set(it).let { true } }) { _, _, _, cs ->
                try {
                    val exit = thread { cs.single()() }
                    assertTrue(sampled.await(5, TimeUnit.SECONDS))
                    thread { throw IllegalStateException("background boom") }.join(5_000)
                    sampleGate.countDown()
                    exit.join(5_000)
                    val end = payload(checkNotNull(healthUp.get())).events().single { it.pr("event").content == "app_session_end" }
                    assertEquals(JsonPrimitive(false), end.getValue("properties").jsonObject["clean_exit"])
                } finally {
                    sampleGate.countDown()
                }
            }
        }

    @Test
    fun `crash handler bounds stalled telemetry and crash report saves`() =
        withDir { dir ->
            fun assertBounded(
                started: CountDownLatch,
                release: CountDownLatch,
                block: () -> Unit,
            ) {
                try {
                    val t0 = System.nanoTime()
                    block()
                    val ms = (System.nanoTime() - t0) / 1_000_000L
                    assertTrue(started.await(5, TimeUnit.SECONDS) && ms < CRASH_FLUSH_TIMEOUT_MS + 1_500L && release.count == 1L)
                } finally {
                    release.countDown()
                }
            }
            val (tStarted, tRelease) = CountDownLatch(1) to CountDownLatch(1)
            val pausedDir =
                object : File(dir.path) {
                    override fun listFiles() =
                        super.listFiles().also {
                            tStarted.countDown()
                            tRelease.await(15, TimeUnit.SECONDS)
                        }
                }
            withCrashEnv(File(dir, "t").apply { mkdirs() }, batchDir = pausedDir) { g, _, _, _ ->
                assertBounded(tStarted, tRelease) { g.handle(IllegalStateException("boom")) }
            }
            val (cStarted, cRelease) = CountDownLatch(1) to CountDownLatch(1)
            val cBuf = File(dir, "cb").apply { mkdirs() }
            withCrashEnv(File(dir, "c").apply { mkdirs() }, batchDir = cBuf, onSave = {
                cStarted.countDown()
                cRelease.await(15, TimeUnit.SECONDS)
            }, onTel = { false }) { g, _, b, _ ->
                assertBounded(cStarted, cRelease) { g.handle(IllegalStateException("boom")) }
                val saved = b.list().single().let(b::read)
                assertTrue(saved.contains("app_session_end") && saved.contains("\"clean_exit\":false"))
            }
        }
}

private class StalledFootprintProcess : Process() {
    private val stopped = CountDownLatch(1)
    val closed = CountDownLatch(1)
    val entered = CountDownLatch(1)
    val reading = CountDownLatch(1)
    val reaped = AtomicBoolean(false)
    val readerThread = AtomicReference<Thread?>()
    private val stdout =
        object : InputStream() {
            override fun read() =
                -1.also {
                    readerThread.compareAndSet(null, Thread.currentThread())
                    reading.countDown()
                    closed.await()
                }

            override fun close() = closed.countDown()
        }

    override fun getInputStream() = stdout

    override fun getOutputStream(): OutputStream = OutputStream.nullOutputStream()

    override fun getErrorStream(): InputStream = InputStream.nullInputStream()

    override fun waitFor() = 137.also { waitFor(0, TimeUnit.SECONDS) }

    override fun waitFor(
        timeout: Long,
        unit: TimeUnit,
    ): Boolean {
        entered.countDown()
        stopped.await()
        return (!isAlive).also { if (it) reaped.set(true) }
    }

    override fun exitValue() = if (isAlive) throw IllegalThreadStateException() else 137

    override fun destroy() = stopped.countDown()

    override fun isAlive() = stopped.count > 0
}
