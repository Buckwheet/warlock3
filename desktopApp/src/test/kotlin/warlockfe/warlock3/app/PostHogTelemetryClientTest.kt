package warlockfe.warlock3.app

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.io.ByteArrayInputStream
import java.io.File
import java.net.ServerSocket
import java.net.Socket
import java.nio.file.Files
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import java.util.zip.GZIPInputStream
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
    ) = PostHogTelemetryClient(buffer, { prefs }, appRelease, host, POSTHOG_API_KEY, transport, CoroutineScope(Dispatchers.Unconfined))

    private fun payload(text: String) = Json.parseToJsonElement(text).jsonObject

    private fun JsonObject.events() = (getValue("batch") as JsonArray).map { it.jsonObject }

    private fun JsonObject.props() = events().first().getValue("properties").jsonObject

    private fun JsonObject.pr(key: String) = getValue(key).jsonPrimitive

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
            events.forEach {
                val eventProps = it.getValue("properties").jsonObject
                assertEquals("false", eventProps.pr("\$process_person_profile").content)
                assertTrue(runCatching { UUID.fromString(it.pr("distinct_id").content) }.isSuccess)
            }
            assertEquals(1, events.map { it.pr("distinct_id").content }.toSet().size)
            val firstProps = events.first().getValue("properties").jsonObject
            assertFalse(firstProps.containsKey("os_name") || firstProps.containsKey("renderer"))
            assertTrue(c.previewNextPayload().contains("\n"))
            val profiled = client(dir, on.copy(systemProfile = true))
            profiled.recordInteraction("story_page_scroll", 2.0)
            val profileEvent = payload(profiled.previewNextPayload()).events().single()
            val profileProps = profileEvent.getValue("properties").jsonObject
            assertTrue(profileProps.pr("os_name").content.isNotBlank())
            assertTrue(profileProps.pr("renderer").content.isNotBlank())
            assertTrue(profileEvent.pr("distinct_id").content != events.first().pr("distinct_id").content)
            val path = "C:\\Users\\alice\\secret.txt"
            val captured = mutableListOf<String>()
            val capture: suspend (String, ByteArray) -> Boolean = { _, body ->
                captured += String(GZIPInputStream(ByteArrayInputStream(body)).readAllBytes())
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
            val bug = payload(captured.single()).events().single { it.pr("event").content == POSTHOG_BUG_REPORT_EVENT }
            val props = bug.getValue("properties").jsonObject
            assertEquals(summary.trim().take(1000), props.pr("summary").content)
            assertTrue(props.pr("summary").content.contains("alice\\secret.txt"))
            val metrics = props.getValue("metrics").jsonObject
            assertEquals(FILTERED_TEXT, metrics.pr("path").content)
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
        runBlocking {
            val accepted = CountDownLatch(1)
            val closed = CountDownLatch(1)
            val returned = CountDownLatch(1)
            val socketRef = AtomicReference<Socket?>(null)
            val server = ServerSocket(0)
            val peer =
                launch(Dispatchers.IO) {
                    runCatching {
                        server.accept().use { socket ->
                            socketRef.set(socket)
                            accepted.countDown()
                            runCatching { while (socket.getInputStream().read() != -1) Unit }.also { closed.countDown() }
                        }
                    }
                }
            try {
                val job =
                    launch(Dispatchers.Default) {
                        defaultPostHogTransport("http://127.0.0.1:${server.localPort}/batch/", byteArrayOf(1, 2, 3))
                        returned.countDown()
                    }
                assertTrue(accepted.await(5, TimeUnit.SECONDS))
                withTimeout(5_000) { job.cancelAndJoin() }
                assertTrue(job.isCancelled)
                assertTrue(closed.await(5, TimeUnit.SECONDS))
                assertEquals(1L, returned.count)
            } finally {
                runCatching { socketRef.get()?.close() }
                runCatching { server.close() }
                runCatching { withTimeout(5_000) { peer.join() } }
            }
        }
}
