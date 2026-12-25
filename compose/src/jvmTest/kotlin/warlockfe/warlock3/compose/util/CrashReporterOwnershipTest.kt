package warlockfe.warlock3.compose.util

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.io.File
import java.net.ServerSocket
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.zip.GZIPInputStream
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertSame
import kotlin.test.assertTrue

class CrashReporterOwnershipTest {
    private var original: Thread.UncaughtExceptionHandler? = null

    @BeforeTest fun saveHandler() {
        original = Thread.getDefaultUncaughtExceptionHandler()
    }

    @AfterTest fun restoreHandler() {
        Thread.setDefaultUncaughtExceptionHandler(original)
    }

    @Test
    fun reportsAnAnonymousExceptionEventToPostHog() {
        var upload: Triple<String, ByteArray, Thread>? = null
        var report: Pair<String, String>? = null
        val order = mutableListOf<String>()
        val reporter =
            SentryCrashReporter("desktop", "3.2.0", isRelease = true) { u, b ->
                order += "upload"
                upload = Triple(u, b, Thread.currentThread())
                true
            }
        val message = "cannot read private/秘密.txt or \"/Users/a/Private Folder/secret.txt\" or C:\\Users\\a\\secret.txt " + "x".repeat(700)
        reporter.report(IllegalStateException(message)) { id, json ->
            order += "report"
            report = id to json
        }
        val (url, body, uploadThread) = checkNotNull(upload)
        val (_, json) = checkNotNull(report)
        assertEquals("https://us.i.posthog.com/batch/", url)
        assertEquals(listOf("report", "upload"), order)
        assertTrue(uploadThread !== Thread.currentThread(), "upload must run off the crashing thread")
        val uploaded = GZIPInputStream(body.inputStream()).bufferedReader().use { it.readText() }
        val payload = Json.parseToJsonElement(json).jsonObject
        assertEquals(POSTHOG_CRASH_API_KEY, payload.getValue("api_key").jsonPrimitive.content)
        val event = (payload.getValue("batch") as JsonArray).single().jsonObject
        assertEquals("\$exception", event.getValue("event").jsonPrimitive.content)
        UUID.fromString(event.getValue("distinct_id").jsonPrimitive.content)
        val props = event.getValue("properties").jsonObject
        assertEquals("false", props.getValue("\$process_person_profile").jsonPrimitive.content)
        assertEquals("true", props.getValue("\$geoip_disable").jsonPrimitive.content)
        assertEquals("desktop@3.2.0", props.getValue("app_release").jsonPrimitive.content)
        assertEquals("java.lang.IllegalStateException", props.getValue("\$exception_type").jsonPrimitive.content)
        val scrubbed = props.getValue("\$exception_message").jsonPrimitive.content
        assertTrue(scrubbed.length == 500 && scrubbed.startsWith("cannot read <path> or <path> or <path>"), scrubbed)
        val secrets = listOf("秘密", "private/", "secret.txt", "Private Folder", "/Users/a", "C:\\Users\\a")
        for (secret in secrets) assertFalse(json.contains(secret) || uploaded.contains(secret), "$secret leaked")
        val trace = props.getValue("\$exception_stack_trace").jsonPrimitive.content
        val frames = trace.lines()
        assertTrue(frames.size in 1..30 && frames.first().matches(Regex("""[\w.$]+\.\w+\([\w.$-]+:\d+\)""")), frames.first())
    }

    @Test
    fun stalledUploadIsCancelledAtTheDeadlineAndReleasesWorkerAndSocket() {
        ServerSocket(0).use { server ->
            val closed = CountDownLatch(1)
            val acceptor =
                Thread {
                    runCatching {
                        server.accept().use { socket ->
                            socket.getInputStream().readAllBytes()
                            closed.countDown()
                        }
                    }
                }
            acceptor.isDaemon = true
            acceptor.start()
            var upload: Pair<Thread, Boolean>? = null
            val reporter =
                SentryCrashReporter("desktop", "3.2.0", isRelease = true) { _, body ->
                    upload = Thread.currentThread() to postToPostHog("http://127.0.0.1:${server.localPort}/batch/", body)
                    true
                }
            val startedAt = System.nanoTime()
            reporter.report(IllegalStateException("stalled upload")) { _, _ -> }
            val elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startedAt)
            val (worker, result) = checkNotNull(upload)
            assertEquals(false, result)
            assertFalse(worker.isAlive, "upload worker still running after the deadline")
            assertTrue(elapsedMs in 3_500..8_000, "report returned after ${elapsedMs}ms")
            assertTrue(closed.await(5, TimeUnit.SECONDS), "connection was not released at the deadline")
        }
    }

    @Test
    fun negativeControls() {
        val source = "src/commonJvmAndroidMain/kotlin/warlockfe/warlock3/compose/util/SentryCrashReporter.kt"
        val sources = listOf(source, "../iosApp/iosApp/iOSApp.swift").map { File(it).readText() }
        assertFalse(sources.any { it.contains("o4508437273378816.ingest.us.sentry.io") })
        assertFalse(sources.any { it.contains("io.sentry") || it.contains("SentrySDK") || it.contains("phx_") })
        val handled = CountDownLatch(1)
        val sentinel = Thread.UncaughtExceptionHandler { _, _ -> handled.countDown() }
        Thread.setDefaultUncaughtExceptionHandler(sentinel)
        var sent = false
        val reporter =
            SentryCrashReporter("desktop", "3.2.0", isRelease = false) { _, _ ->
                sent = true
                true
            }
        reporter.start { _, _ -> sent = true }
        assertSame(sentinel, Thread.getDefaultUncaughtExceptionHandler())
        Thread { throw IllegalStateException("debug boom") }.start()
        assertTrue(handled.await(5, TimeUnit.SECONDS))
        assertFalse(sent)
    }
}
