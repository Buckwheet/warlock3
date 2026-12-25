package warlockfe.warlock3.app

import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.ui.text.AnnotatedString
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import warlockfe.warlock3.compose.ui.window.InteractionProfiling
import warlockfe.warlock3.compose.ui.window.InteractionSample
import warlockfe.warlock3.compose.ui.window.LazyListMeasuredScrollModel
import warlockfe.warlock3.compose.ui.window.StreamTextLine
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.net.InetAddress
import java.net.ServerSocket
import java.nio.file.Files
import java.util.UUID
import java.util.concurrent.atomic.AtomicReference
import java.util.zip.GZIPInputStream
import kotlin.concurrent.thread
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * CI-friendly performance and privacy contracts. Deliberately self-contained: no host-specific
 * paths, secrets or runner configuration, only the optional [PREFIX_SUM_BUDGET_ENV] override.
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

        val samples = mutableListOf<InteractionSample>()
        InteractionProfiling.enabled = true
        InteractionProfiling.onInteraction = { samples += it }
        val model =
            LazyListMeasuredScrollModel(
                state = LazyListState(),
                itemCount = { lines.size },
                keyAt = { index -> lines.getOrNull(index)?.serialNumber },
                isRendered = { true },
                measuredHeights = measuredHeights,
            )
        assertEquals(expectedContentSize, model.contentSize, 1e-6)

        val sample = samples.single { it.name == "prefix_sum_rebuild" }
        assertEquals(lines.size, sample.itemCount)
        val maxMs = System.getenv(PREFIX_SUM_BUDGET_ENV)?.toDoubleOrNull() ?: 500.0
        assertTrue(
            sample.durationMs < maxMs,
            "prefix_sum_rebuild for ${lines.size} lines took ${sample.durationMs} ms (budget $maxMs ms)",
        )
    }

    @Test
    fun `posthog wire payload is anonymous and scrubs secret paths`() {
        val dir = Files.createTempDirectory("perf-contract-posthog").toFile()
        try {
            val secretPath = "C:\\Users\\alice\\secret.txt"
            val server = ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))
            val captured = CompletableDeferred<CapturedRequest>()
            val serverFailure = AtomicReference<Throwable?>(null)
            val handler =
                thread(name = "perf-contract-loopback") {
                    try {
                        server.accept().use { socket ->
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
                        String(GZIPInputStream(ByteArrayInputStream(request.body)).readAllBytes(), Charsets.UTF_8)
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
                        events.single { it.getValue("event").jsonPrimitive.content == "interaction_timing" }
                    val props = interaction.getValue("properties").jsonObject
                    assertEquals("[filtered]", props.getValue("name").jsonPrimitive.content)
                    assertEquals("windows", props.getValue("os_name").jsonPrimitive.content)
                    assertEquals("metal", props.getValue("renderer").jsonPrimitive.content)
                    assertEquals(JsonPrimitive(3), props["item_count"])
                    listOf(secretPath, "alice", "secret.txt", "C:\\Users").forEach { probe ->
                        assertFalse(wireText.contains(probe), "wire payload leaked $probe")
                    }
                } finally {
                    // Join the client job before the fixture directory is removed: a flush that
                    // timed out can still be writing its local batch.
                    runBlocking { clientJob.cancelAndJoin() }
                }
            } finally {
                try {
                    server.close()
                } catch (_: Exception) {
                    // Closing an already-failed listener must not mask the test failure.
                }
                handler.join(5_000)
            }
        } finally {
            dir.deleteRecursively()
        }
    }

    private companion object {
        const val PREFIX_SUM_BUDGET_ENV = "WARLOCK_PERF_PREFIX_SUM_MAX_MS"
    }
}
