package warlockfe.warlock3.app

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.runComposeUiTest
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import warlockfe.warlock3.compose.desktop.theme.WarlockDesktopTheme
import warlockfe.warlock3.compose.ui.window.ComposeTextStream
import warlockfe.warlock3.compose.ui.window.InteractionProfiling
import warlockfe.warlock3.compose.ui.window.InteractionSample
import warlockfe.warlock3.compose.ui.window.LazyListMeasuredScrollModel
import warlockfe.warlock3.compose.ui.window.StreamTextLine
import warlockfe.warlock3.compose.ui.window.StreamWindowData
import warlockfe.warlock3.compose.ui.window.StreamWorkQueue
import warlockfe.warlock3.compose.ui.window.WindowUiState
import warlockfe.warlock3.compose.ui.window.WindowView
import warlockfe.warlock3.compose.util.HighlightIndex
import warlockfe.warlock3.compose.util.ProvideSafeClipboard
import warlockfe.warlock3.core.text.StyleDefinition
import warlockfe.warlock3.core.text.StyledString
import warlockfe.warlock3.core.util.SharedDispatchers
import warlockfe.warlock3.core.util.SoundPlayer
import warlockfe.warlock3.core.window.WindowInfo
import warlockfe.warlock3.core.window.WindowType
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.nio.file.Files
import java.util.Collections
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import java.util.zip.GZIPInputStream
import kotlin.concurrent.thread
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * CI-friendly performance and privacy contracts. Deliberately self-contained: no host-specific
 * paths, secrets or runner configuration, only the optional budget environment overrides below.
 */
class PerformanceContractTest {
    private data class CapturedRequest(
        val headers: String,
        val body: ByteArray,
    )

    @AfterTest
    fun resetProfiling() {
        InteractionProfiling.enabled = false
        InteractionProfiling.onInteraction = null
    }

    @Test
    fun `story scroll prefix sum rebuild stays within budget for 2000 lines`() {
        val lines =
            List(2000) { index ->
                StreamTextLine(
                    text = AnnotatedString("story line $index"),
                    entireLineStyle = null,
                    serialNumber = index.toLong() * 2 + 10,
                    showWhenClosed = null,
                    isPrompt = false,
                )
            }
        val measuredHeights = mutableStateMapOf<Long, Int>()
        var measuredSum = 0L
        var measuredCount = 0
        for ((index, line) in lines.withIndex()) {
            if (index % 4 == 0 || index % 4 == 1) {
                val height = 18 + (index % 7)
                measuredHeights[line.serialNumber] = height
                measuredSum += height
                measuredCount++
            }
        }
        val average = measuredSum.toDouble() / measuredCount
        val expectedContentSize = measuredSum + (lines.size - measuredCount) * average
        val firstVisibleIndex = 1235
        val firstVisibleScrollOffset = 7
        val expectedScrollOffset =
            (0 until firstVisibleIndex).sumOf { index ->
                if (index % 4 == 0 || index % 4 == 1) (18 + (index % 7)).toDouble() else average
            } + firstVisibleScrollOffset

        val model =
            LazyListMeasuredScrollModel(
                state = LazyListState(firstVisibleIndex, firstVisibleScrollOffset),
                itemCount = { lines.size },
                keyAt = { index -> lines.getOrNull(index)?.serialNumber },
                isRendered = { true },
                measuredHeights = measuredHeights,
            )
        val samples = mutableListOf<InteractionSample>()
        // Enable profiling only for the timed cold read so a rebuild moved into model construction
        // cannot emit the sample before the stopwatch starts.
        InteractionProfiling.enabled = true
        InteractionProfiling.onInteraction = { samples += it }
        // Time the whole cold read: the model derives the average measured height before the
        // prefix_sum_rebuild span opens, so that work is part of the user-visible latency too.
        val startedAt = System.nanoTime()
        val contentSize = model.contentSize
        val scrollOffset = model.scrollOffset
        val coldReadMs = (System.nanoTime() - startedAt) / 1_000_000.0
        InteractionProfiling.onInteraction = null
        InteractionProfiling.enabled = false
        assertEquals(expectedContentSize, contentSize, 1e-6)
        assertEquals(expectedScrollOffset, scrollOffset, 1e-6)

        val sample = samples.single { it.name == "prefix_sum_rebuild" }
        assertEquals(lines.size, sample.itemCount)
        val maxMs = System.getenv(PREFIX_SUM_BUDGET_ENV)?.toDoubleOrNull() ?: 500.0
        assertTrue(
            coldReadMs < maxMs,
            "cold contentSize read for ${lines.size} lines took $coldReadMs ms (budget $maxMs ms)",
        )
    }

    @Test
    fun `25 concurrent tab io loops leave a fresh control coroutine on SharedDispatchers io unstarved`() =
        runBlocking {
            val loopCount = 25
            val budgetMs = System.getenv(DISPATCHER_BUDGET_ENV)?.toDoubleOrNull() ?: 500.0
            val started = CountDownLatch(loopCount)
            val release = CountDownLatch(1)
            val scope = CoroutineScope(SupervisorJob() + SharedDispatchers.io)
            val loops =
                List(loopCount) {
                    scope.launch {
                        started.countDown()
                        // Blocks its IO worker the way an open tab's socket read loop does.
                        release.await(30, TimeUnit.SECONDS)
                    }
                }
            try {
                assertTrue(
                    started.await(5, TimeUnit.SECONDS),
                    "only ${loopCount - started.count} of $loopCount tab IO loops got a worker",
                )
                val dispatchedAt = System.nanoTime()
                val control = CompletableDeferred<Long>()
                scope.launch { control.complete(System.nanoTime()) }
                val completedAt = withTimeoutOrNull(5_000) { control.await() }
                assertNotNull(completedAt, "fresh control coroutine starved behind $loopCount tab loops")
                val elapsedMs = (completedAt - dispatchedAt) / 1_000_000.0
                assertEquals(loopCount, loops.count { it.isActive }, "a tab loop exited before the release gate")
                assertTrue(
                    elapsedMs < budgetMs,
                    "fresh control coroutine took $elapsedMs ms with $loopCount tab loops held (budget $budgetMs ms)",
                )
            } finally {
                release.countDown()
                // Cancel the parent job before joining so both the tab loops and the control
                // coroutine are covered even when the assertion path failed or timed out.
                scope.cancel()
                withTimeout(5_000) { scope.coroutineContext[Job]?.join() }
            }
        }

    @OptIn(ExperimentalTestApi::class)
    @Test
    fun `high frequency stream appends keep window layout latency bounded with no uncaught exceptions`() =
        runComposeUiTest {
            mainClock.autoAdvance = false
            val budgetMs = System.getenv(STRESS_BUDGET_ENV)?.toDoubleOrNull() ?: 500.0
            val uncaught = Collections.synchronizedList(mutableListOf<Throwable>())
            val previousHandler = Thread.getDefaultUncaughtExceptionHandler()
            val scope =
                CoroutineScope(
                    SupervisorJob() +
                        Dispatchers.Default +
                        CoroutineExceptionHandler { _, error -> uncaught += error },
                )
            val queue = StreamWorkQueue(scope)
            val stream =
                ComposeTextStream(
                    id = "stress",
                    maxLines = 600,
                    markLinks = false,
                    showImages = false,
                    showTimestamps = false,
                    suppressPrompts = false,
                    highlights = MutableStateFlow(HighlightIndex(emptyList())),
                    names = MutableStateFlow(emptyList()),
                    ignores = MutableStateFlow(emptyList()),
                    alterations = MutableStateFlow(emptyList()),
                    presets = MutableStateFlow(emptyMap()),
                    monoFont = MutableStateFlow(null),
                    soundPlayer =
                        object : SoundPlayer {
                            override suspend fun playSound(filename: String): String? = null
                        },
                    workQueue = queue,
                    scope = scope,
                )
            val uiState =
                WindowUiState(
                    name = "main",
                    windowInfo =
                        mutableStateOf(
                            WindowInfo(
                                name = "main",
                                title = "Main",
                                subtitle = null,
                                windowType = WindowType.STREAM,
                                showTimestamps = false,
                                backgroundImage = null,
                            ),
                        ),
                    style = StyleDefinition(),
                    data = StreamWindowData(stream),
                )
            val warmupLines = 50
            val stressLines = 500
            val linesPerFrame = 20
            val frameLatencies = mutableListOf<Double>()
            val rebuildSamples = mutableListOf<InteractionSample>()
            Thread.setDefaultUncaughtExceptionHandler { _, error -> uncaught += error }
            var primaryFailure: Throwable? = null
            try {
                try {
                    runBlocking {
                        repeat(warmupLines) { appendStressLine(stream, it) }
                        withTimeout(10_000) { stream.lines.first { it.size == warmupLines } }
                    }
                    setContent {
                        WarlockDesktopTheme(isDark = false) {
                            ProvideSafeClipboard {
                                Box(Modifier.size(320.dp, 240.dp)) {
                                    WindowView(
                                        uiState = uiState,
                                        canHide = false,
                                        defaultStyle = StyleDefinition(),
                                        isSelected = true,
                                        openWindows = listOf("main"),
                                        menuData = null,
                                        onActionClick = { null },
                                        onCloseClick = {},
                                        onOpenWindowSettings = {},
                                        onSelect = {},
                                        showHeader = false,
                                        clearStream = {},
                                    )
                                }
                            }
                        }
                    }
                    waitForIdle()
                    repeat(3) {
                        mainClock.advanceTimeByFrame()
                        waitForIdle()
                    }
                    InteractionProfiling.enabled = true
                    InteractionProfiling.onInteraction = { sample ->
                        if (sample.name == "prefix_sum_rebuild") rebuildSamples += sample
                    }
                    repeat(stressLines / linesPerFrame) { frame ->
                        val firstLine = warmupLines + frame * linesPerFrame
                        runBlocking {
                            repeat(linesPerFrame) { offset -> appendStressLine(stream, firstLine + offset) }
                            withTimeout(10_000) { queue.awaitFlushed() }
                        }
                        val newestLine = stressLineText(firstLine + linesPerFrame - 1)
                        val frameStart = System.nanoTime()
                        advanceFramesUntilDisplayed(newestLine)
                        frameLatencies += (System.nanoTime() - frameStart) / 1_000_000.0
                    }
                    assertEquals(warmupLines + stressLines, stream.lines.value.size, "stream did not retain every appended line")
                    onNodeWithText(stressLineText(warmupLines + stressLines - 1)).assertIsDisplayed()
                    val maxFrameMs = frameLatencies.max()
                    assertTrue(maxFrameMs < budgetMs, "slowest stress frame took $maxFrameMs ms (budget $budgetMs ms)")
                    assertTrue(rebuildSamples.isNotEmpty(), "no prefix_sum_rebuild samples recorded during the stress frames")
                    val maxRebuildMs = rebuildSamples.maxOf { it.durationMs }
                    assertTrue(maxRebuildMs < budgetMs, "slowest scroll-model rebuild took $maxRebuildMs ms (budget $budgetMs ms)")
                } catch (t: Throwable) {
                    primaryFailure = t
                    throw t
                } finally {
                    scope.cancel()
                    val joined = runBlocking { withTimeoutOrNull(5_000) { scope.coroutineContext[Job]?.join() } }
                    if (joined == null) {
                        val leaked = AssertionError("stream work queue did not stop within 5s after cancellation")
                        if (primaryFailure != null) primaryFailure.addSuppressed(leaked) else throw leaked
                    }
                }
                assertTrue(uncaught.isEmpty(), "uncaught exceptions during stream/layout stress: $uncaught")
            } finally {
                InteractionProfiling.enabled = false
                InteractionProfiling.onInteraction = null
                Thread.setDefaultUncaughtExceptionHandler(previousHandler)
            }
        }

    private fun stressLineText(index: Int): String = "stress line $index " + "x".repeat(index % 23)

    // With auto-advance off, recomposition and layout can spill past one clock tick, so keep
    // ticking until the newest line is actually displayed and let the caller time the whole wait.
    @OptIn(ExperimentalTestApi::class)
    private fun ComposeUiTest.advanceFramesUntilDisplayed(text: String) {
        repeat(30) {
            mainClock.advanceTimeByFrame()
            waitForIdle()
            try {
                onNodeWithText(text).assertIsDisplayed()
                return
            } catch (_: AssertionError) {
                // Keep ticking until the newest line is displayed.
            }
        }
        onNodeWithText(text).assertIsDisplayed()
    }

    private suspend fun appendStressLine(
        stream: ComposeTextStream,
        index: Int,
    ) = stream.appendLine(StyledString(stressLineText(index)), ignoreWhenBlank = false, showWhenClosed = null)

    @Test
    fun `posthog wire payload is anonymous and scrubs secret paths`() {
        val dir = Files.createTempDirectory("perf-contract-posthog").toFile()
        try {
            val secretPath = "C:\\Users\\alice\\secret.txt"
            val server = ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))
            val captured = CompletableDeferred<CapturedRequest>()
            val serverFailure = AtomicReference<Throwable?>(null)
            // Teardown owns every socket the handler may be blocked on, so closing the fixture
            // reliably unblocks accept() and reads even when the test fails mid-request.
            val socketLock = Any()
            var tearingDown = false
            val acceptedSockets = mutableListOf<Socket>()
            val handler =
                thread(name = "perf-contract-loopback") {
                    try {
                        server.accept().use { socket ->
                            val accepted =
                                synchronized(socketLock) {
                                    if (tearingDown) false else acceptedSockets.add(socket)
                                }
                            if (!accepted) return@thread
                            socket.soTimeout = 5_000
                            val input = socket.getInputStream()
                            val headerBytes = ByteArrayOutputStream()
                            val tail = ArrayDeque<Int>(4)
                            while (true) {
                                val b = input.read()
                                if (b == -1) error("connection closed before request headers completed")
                                headerBytes.write(b)
                                if (tail.size == 4) tail.removeFirst()
                                tail.addLast(b)
                                if (tail.toList() == listOf(13, 10, 13, 10)) break
                            }
                            val headers = headerBytes.toString(Charsets.ISO_8859_1)
                            val contentLength =
                                headers
                                    .lineSequence()
                                    .single { it.startsWith("Content-Length:", ignoreCase = true) }
                                    .substringAfter(':')
                                    .trim()
                                    .toInt()
                            val body = input.readNBytes(contentLength)
                            check(body.size == contentLength) {
                                "expected $contentLength body bytes, read ${body.size}"
                            }
                            captured.complete(CapturedRequest(headers, body))
                            val response = "HTTP/1.1 200 OK\r\nContent-Length: 0\r\nConnection: close\r\n\r\n"
                            socket.getOutputStream().apply {
                                write(response.toByteArray(Charsets.ISO_8859_1))
                                flush()
                            }
                        }
                    } catch (t: Throwable) {
                        serverFailure.set(t)
                        captured.completeExceptionally(t)
                    }
                }
            var primaryFailure: Throwable? = null
            try {
                val clientJob = SupervisorJob()
                val clientScope = CoroutineScope(clientJob + Dispatchers.IO)
                try {
                    val prefs = TelemetryPreferences(interactionTiming = true, systemProfile = true)
                    val client =
                        PostHogTelemetryClient(
                            ringBuffer = TelemetryBatchRingBuffer(File(dir, "batches")),
                            preferences = { prefs },
                            appRelease = "1.2.3",
                            host = "https://127.0.0.1:${server.localPort}",
                            // The client only uploads to an https endpoint; deliver its gzipped body
                            // over plain loopback through the production transport so the test sees
                            // the wire JSON.
                            transport = { _, body ->
                                defaultPostHogTransport(
                                    "http://127.0.0.1:${server.localPort}/batch/",
                                    body,
                                    timeoutMs = 5_000L,
                                )
                            },
                            scope = clientScope,
                            renderer = { "metal" },
                            osName = { "Windows 11" },
                            arch = { "amd64" },
                        )
                    client.recordInteraction(secretPath, 5.0, itemCount = 3)
                    client.flushInteractionSummary()
                    client.recordSessionStart("jvm", 96)
                    runBlocking { withTimeout(5_000) { client.flushAsync().join() } }
                    val request = runBlocking { withTimeout(5_000) { captured.await() } }
                    handler.join(5_000)
                    assertFalse(handler.isAlive)
                    assertNull(serverFailure.get())

                    val requestLine = request.headers.lineSequence().first()
                    assertTrue(
                        requestLine.startsWith("POST "),
                        "expected a POST request line, got: $requestLine",
                    )
                    assertTrue(
                        request.headers
                            .lowercase()
                            .lineSequence()
                            .any {
                                it.startsWith("content-encoding:") &&
                                    it.substringAfter(':').trim() == "gzip"
                            },
                        "expected a gzip-encoded POST body",
                    )
                    val wireText =
                        GZIPInputStream(ByteArrayInputStream(request.body)).use { gzip ->
                            String(gzip.readAllBytes(), Charsets.UTF_8)
                        }
                    val payload = Json.parseToJsonElement(wireText).jsonObject
                    assertEquals(POSTHOG_API_KEY, payload.getValue("api_key").jsonPrimitive.content)
                    val events = (payload.getValue("batch") as JsonArray).map { it.jsonObject }
                    assertTrue(events.isNotEmpty())
                    val uuidPattern = Regex("[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}")
                    events.forEach { event ->
                        val distinctId = event.getValue("distinct_id").jsonPrimitive.content
                        assertTrue(uuidPattern.matches(distinctId), "distinct_id is not a UUID: $distinctId")
                        assertEquals(distinctId, UUID.fromString(distinctId).toString())
                        val props = event.getValue("properties").jsonObject
                        assertEquals(JsonPrimitive(false), props["\$process_person_profile"])
                        assertEquals(JsonPrimitive(true), props["\$geoip_disable"])
                    }
                    val interaction =
                        events.single { it.getValue("event").jsonPrimitive.content == "interaction_summary" }
                    val props = interaction.getValue("properties").jsonObject
                    val row = (props.getValue("interactions") as JsonArray).single().jsonObject
                    assertEquals("[filtered]", row.getValue("name").jsonPrimitive.content)
                    assertEquals("windows", props.getValue("os_name").jsonPrimitive.content)
                    assertEquals("metal", props.getValue("renderer").jsonPrimitive.content)
                    assertEquals(JsonPrimitive(3), row["items_max"])
                    val decodedStrings = payload.collectStrings()
                    listOf(secretPath, "alice", "secret.txt", "C:\\Users").forEach { probe ->
                        assertTrue(
                            decodedStrings.none { it.contains(probe) },
                            "decoded wire payload leaked $probe",
                        )
                    }
                } finally {
                    // Join the client job before the fixture directory is removed: a flush that
                    // timed out can still be writing its local batch.
                    runBlocking { clientJob.cancelAndJoin() }
                }
            } catch (t: Throwable) {
                primaryFailure = t
                throw t
            } finally {
                synchronized(socketLock) {
                    tearingDown = true
                    for (socket in acceptedSockets) {
                        try {
                            socket.close()
                        } catch (_: Exception) {
                            // Closing an already-failed socket must not mask the test failure.
                        }
                    }
                    try {
                        server.close()
                    } catch (_: Exception) {
                        // Closing an already-failed listener must not mask the test failure.
                    }
                }
                handler.join(5_000)
                if (handler.isAlive) {
                    val leaked = AssertionError("loopback handler did not exit after socket teardown")
                    if (primaryFailure != null) {
                        primaryFailure.addSuppressed(leaked)
                    } else {
                        throw leaked
                    }
                }
            }
        } finally {
            dir.deleteRecursively()
        }
    }

    private fun JsonElement.collectStrings(out: MutableList<String> = mutableListOf()): List<String> {
        when (this) {
            is JsonObject -> {
                for ((key, value) in this) {
                    out += key
                    value.collectStrings(out)
                }
            }

            is JsonArray -> {
                forEach { it.collectStrings(out) }
            }

            is JsonPrimitive -> {
                if (isString) out += content
            }
        }
        return out
    }

    private companion object {
        const val PREFIX_SUM_BUDGET_ENV = "WARLOCK_PERF_PREFIX_SUM_MAX_MS"
        const val DISPATCHER_BUDGET_ENV = "WARLOCK_PERF_DISPATCHER_MAX_MS"
        const val STRESS_BUDGET_ENV = "WARLOCK_PERF_STRESS_MAX_MS"
    }
}
