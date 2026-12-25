package warlockfe.warlock3.app

import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import java.io.ByteArrayInputStream
import java.io.File
import java.net.InetSocketAddress
import java.nio.file.Files
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.zip.GZIPInputStream
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class PostHogTelemetryClientTest {
    private fun withDir(block: (File) -> Unit) {
        val dir = Files.createTempDirectory("posthog-client-test").toFile()
        runCatching { block(dir) }.also { dir.deleteRecursively() }.getOrThrow()
    }

    private fun client(
        dir: File,
        prefs: () -> TelemetryPreferences = { TelemetryPreferences() },
        transport: suspend (String, ByteArray) -> Boolean = { _, _ -> true },
        appRelease: String = "1.2.3",
        host: String = POSTHOG_HOST,
        apiKey: String = POSTHOG_API_KEY,
        buffer: TelemetryBatchRingBuffer = TelemetryBatchRingBuffer(dir),
    ) = PostHogTelemetryClient(buffer, prefs, appRelease, host, apiKey, transport, CoroutineScope(Dispatchers.Unconfined))

    private fun payload(text: String) = Json.parseToJsonElement(text).jsonObject

    private fun JsonObject.events() = (getValue("batch") as JsonArray).map { it.jsonObject }

    private fun JsonObject.one() = events().single().getValue("properties").jsonObject

    private fun JsonObject.str(key: String) = getValue(key).jsonPrimitive.content

    private fun JsonObject.obj(key: String) = getValue(key).jsonObject

    private fun JsonObject.bool(key: String) = getValue(key).jsonPrimitive.boolean

    private fun JsonObject.int(key: String) = getValue(key).jsonPrimitive.int

    private fun gzipText(bytes: ByteArray) = GZIPInputStream(ByteArrayInputStream(bytes)).bufferedReader().use { it.readText() }

    private fun flush(client: PostHogTelemetryClient) = runBlocking { client.flushAsync().join() }

    @Test
    fun `events are anonymous with ephemeral distinct id and preference gating`() =
        withDir { dir ->
            val off = client(dir)
            off.recordInteraction("story_page_scroll", 1.0)
            assertEquals(emptyList(), payload(off.previewNextPayload()).events())

            val c = client(dir, { TelemetryPreferences(interactionTiming = true) })
            c.recordInteraction("story_page_scroll", 12.5, 3)
            c.recordInteraction("group_hud_recompose", 2.0)
            val preview = payload(c.previewNextPayload())
            val events = preview.events()
            assertEquals(2, events.size)
            events.forEach { event ->
                val props = event.getValue("properties").jsonObject
                assertEquals(false, props.bool("\$process_person_profile"))
                assertEquals("1.2.3", props.str("app_release"))
                assertTrue(runCatching { UUID.fromString(event.str("distinct_id")) }.isSuccess)
            }
            assertEquals(1, events.map { it.str("distinct_id") }.toSet().size)
            val props = events.first().getValue("properties").jsonObject
            assertEquals(12.5, props.str("duration_ms").toDouble())
            assertEquals(3, props.int("item_count"))
            assertFalse(props.containsKey("os_name") || props.containsKey("renderer"))
            assertTrue(c.previewNextPayload().contains("\n"))
            val profiled = client(dir, { TelemetryPreferences(interactionTiming = true, systemProfile = true) })
            profiled.recordInteraction("story_page_scroll", 2.0)
            val profileProps = payload(profiled.previewNextPayload()).one()
            assertTrue(profileProps.str("os_name").isNotBlank())
            assertTrue(profileProps.str("renderer").isNotBlank())
            val other = payload(profiled.previewNextPayload()).events().single().str("distinct_id")
            assertTrue(other != events.first().str("distinct_id"))
        }

    @Test
    fun `automatic strings are scrubbed while bug report summary is preserved and capped`() =
        withDir { dir ->
            val path = "C:\\Users\\alice\\secret.txt"
            val captured = mutableListOf<String>()
            val capture: suspend (String, ByteArray) -> Boolean = { _, body ->
                captured += gzipText(body)
                true
            }
            val c = client(dir, { TelemetryPreferences(interactionTiming = true) }, capture, appRelease = "C:\\Users\\alice\\release")
            c.recordInteraction(path, 5.0)
            val interaction = payload(c.previewNextPayload()).one()
            assertEquals(FILTERED_TEXT, interaction.str("name"))
            assertEquals(FILTERED_TEXT, interaction.str("app_release"))
            assertFalse(c.previewNextPayload().contains("alice"))
            val summary = "  $path " + "x".repeat(1200) + "  "
            val metrics =
                buildJsonObject {
                    put("path", "C:\\Users\\alice\\metrics.txt")
                    put("count", 7)
                }
            c.submitBugReport(summary, includeMetrics = true, metricsJson = metrics)
            val bug = payload(captured.single()).events().single { it.str("event") == POSTHOG_BUG_REPORT_EVENT }
            val props = bug.getValue("properties").jsonObject
            assertEquals(summary.trim().take(1000), props.str("summary"))
            assertTrue(props.str("summary").contains("alice\\secret.txt"))
            assertEquals(FILTERED_TEXT, props.obj("metrics").str("path"))
            assertEquals(7, props.obj("metrics").int("count"))
            c.submitBugReport("plain summary")
            val plain = payload(captured.last()).one()
            assertFalse(plain.containsKey("metrics"))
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
            val on = { TelemetryPreferences(interactionTiming = true) }
            val c = client(dir, on, transport, host = "https://example.test/", apiKey = "phc_test", buffer = buffer)
            c.recordInteraction("story_page_scroll", 4.0)
            flush(c)
            assertEquals("https://example.test/batch/", sent.single().first)
            val decoded = gzipText(sent.single().second)
            val uploaded = payload(decoded)
            val uploadId = uploaded.events().single().str("distinct_id")
            assertTrue(runCatching { UUID.fromString(uploadId) }.isSuccess)
            val storedText = buffer.read(buffer.list().single())
            assertFalse(storedText.contains(uploadId))
            val stored = payload(storedText)
            assertEquals(uploaded.str("api_key"), stored.str("api_key"))
            assertEquals(uploaded.events().map { it - "distinct_id" }, stored.events())
            assertTrue(stored.events().all { !it.containsKey("distinct_id") })
            assertEquals("phc_test", uploaded.str("api_key"))
            assertEquals(emptyList(), payload(c.previewNextPayload()).events())
            fail = true
            c.recordInteraction("story_page_scroll", 5.0)
            flush(c)
            assertEquals(1, sent.size)
            assertEquals(2, buffer.list().size)
            assertEquals(emptyList(), payload(c.previewNextPayload()).events())
            fail = false
            c.recordInteraction("story_page_scroll", 6.0)
            flush(c)
            assertEquals(1, sent.size)
            assertEquals(1, payload(c.previewNextPayload()).events().size)
            val falseClient = client(File(dir, "false"), on, { _, _ -> false })
            falseClient.recordInteraction("story_page_scroll", 1.0)
            flush(falseClient)
            assertEquals(emptyList(), payload(falseClient.previewNextPayload()).events())
            assertEquals(1, TelemetryBatchRingBuffer(File(dir, "false")).list().size)
        }

    @Test
    fun `an http endpoint never reaches the transport`() =
        withDir { dir ->
            var called = false
            val transport: suspend (String, ByteArray) -> Boolean = { _, _ ->
                called = true
                true
            }
            val buffer = TelemetryBatchRingBuffer(dir)
            val c =
                client(
                    dir,
                    { TelemetryPreferences(interactionTiming = true) },
                    transport,
                    host = "http://insecure.example.test",
                    buffer = buffer,
                )
            c.recordInteraction("story_page_scroll", 4.0)
            flush(c)
            assertFalse(called)
            assertEquals(emptyList(), buffer.list())
            assertEquals(1, payload(c.previewNextPayload()).events().size)
        }

    @Test
    fun `cancelling the default transport releases while the peer withholds its response`() =
        runBlocking {
            val requestSeen = CountDownLatch(1)
            val releasePeer = CountDownLatch(1)
            val returned = AtomicBoolean(false)
            val executor =
                Executors.newCachedThreadPool { runnable ->
                    Thread(runnable, "posthog-withholding-server").apply { isDaemon = true }
                }
            val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
            server.executor = executor
            server.createContext("/batch/") { exchange ->
                requestSeen.countDown()
                releasePeer.await(10, TimeUnit.SECONDS)
                exchange.sendResponseHeaders(200, -1)
                exchange.close()
            }
            server.start()
            try {
                val job =
                    launch(Dispatchers.Default) {
                        defaultPostHogTransport(
                            "http://127.0.0.1:${server.address.port}/batch/",
                            byteArrayOf(1, 2, 3),
                        )
                        returned.set(true)
                    }
                assertTrue(requestSeen.await(5, TimeUnit.SECONDS))
                withTimeout(5_000) { job.cancelAndJoin() }
                assertTrue(job.isCancelled)
                assertFalse(returned.get())
                assertEquals(1L, releasePeer.count)
            } finally {
                releasePeer.countDown()
                server.stop(0)
                executor.shutdownNow()
            }
        }
}
