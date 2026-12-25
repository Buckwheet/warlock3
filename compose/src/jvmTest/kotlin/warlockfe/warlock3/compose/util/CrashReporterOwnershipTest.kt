package warlockfe.warlock3.compose.util

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.io.ByteArrayInputStream
import java.io.File
import java.io.IOException
import java.net.InetAddress
import java.net.ServerSocket
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.zip.GZIPInputStream
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotSame
import kotlin.test.assertSame
import kotlin.test.assertTrue

class CrashReporterOwnershipTest {
    private var original: Thread.UncaughtExceptionHandler? = null

    @BeforeTest
    fun saveHandler() {
        original = Thread.getDefaultUncaughtExceptionHandler()
    }

    @AfterTest
    fun restoreHandler() {
        Thread.setDefaultUncaughtExceptionHandler(original)
    }

    private fun gunzip(body: ByteArray): String = GZIPInputStream(ByteArrayInputStream(body)).bufferedReader().use { it.readText() }

    @Test
    fun reportsAnAnonymousExceptionEventToPostHog() {
        val caller = Thread.currentThread()
        var url: String? = null
        var body: ByteArray? = null
        var uploadThread: Thread? = null
        var report: Pair<String, String>? = null
        val order = mutableListOf<String>()
        val reporter =
            SentryCrashReporter("desktop", "3.2.0", isRelease = true) { u, b ->
                order += "upload"
                uploadThread = Thread.currentThread()
                url = u
                body = b
                true
            }
        val message =
            "cannot read private/secret.txt or \"/Users/alice/Private Folder/secret.txt\" or C:\\Users\\alice\\secret.txt " +
                "x".repeat(700)
        reporter.report(IllegalStateException(message)) { id, json ->
            order += "report"
            report = id to json
        }

        assertEquals("https://us.i.posthog.com/batch/", url)
        assertEquals(listOf("report", "upload"), order)
        assertTrue(uploadThread != null && uploadThread !== caller, "upload must run off the crashing thread")
        val (reportedId, json) = checkNotNull(report)
        assertEquals(json, body?.let(::gunzip))
        UUID.fromString(reportedId)
        val payload = Json.parseToJsonElement(json).jsonObject
        assertEquals("phc_snMgoDEM3dEDGLNwVw3yACAxjq5kNBcTr5SUSJXGWGS9", payload.getValue("api_key").jsonPrimitive.content)
        val event = (payload.getValue("batch") as JsonArray).single().jsonObject
        assertEquals("\$exception", event.getValue("event").jsonPrimitive.content)
        UUID.fromString(event.getValue("distinct_id").jsonPrimitive.content)
        val props = event.getValue("properties").jsonObject
        assertEquals(false, props.getValue("\$process_person_profile").jsonPrimitive.boolean)
        assertEquals(true, props.getValue("\$geoip_disable").jsonPrimitive.boolean)
        assertEquals("desktop@3.2.0", props.getValue("app_release").jsonPrimitive.content)
        assertEquals("java.lang.IllegalStateException", props.getValue("\$exception_type").jsonPrimitive.content)
        val scrubbed = props.getValue("\$exception_message").jsonPrimitive.content
        assertEquals(500, scrubbed.length)
        assertTrue(scrubbed.startsWith("cannot read <path> or <path> or <path>"), scrubbed)
        assertFalse(scrubbed.contains("secret.txt"))
        assertFalse(scrubbed.contains("Private"))
        assertFalse(scrubbed.contains("Folder"))
        assertFalse(scrubbed.contains("private/"))
        assertFalse(scrubbed.contains("/Users/alice") || scrubbed.contains("C:\\Users\\alice"))
        assertFalse(json.contains("secret.txt"))
        assertFalse(json.contains("Private Folder"))
        val trace = props.getValue("\$exception_stack_trace").jsonPrimitive.content
        val frames = trace.lines()
        assertTrue(frames.isNotEmpty() && frames.size <= 30)
        assertTrue(frames.first().matches(Regex("""[\w.$]+\.\w+\([\w.$-]+:\d+\)""")), frames.first())
    }

    @Test
    fun releaseBuildsInstallAChainedHandlerAndStopRestoresIt() {
        val chained = CountDownLatch(1)
        val sentinel = Thread.UncaughtExceptionHandler { _, _ -> chained.countDown() }
        Thread.setDefaultUncaughtExceptionHandler(sentinel)
        val uploaded = CountDownLatch(1)
        var reportedId: String? = null
        val reporter =
            SentryCrashReporter("android", "3.2.1", isRelease = true) { _, _ ->
                uploaded.countDown()
                true
            }
        reporter.start { id, _ -> reportedId = id }
        assertFalse(Thread.getDefaultUncaughtExceptionHandler() === sentinel)

        Thread { throw IllegalStateException("handler boom") }.also {
            it.start()
            it.join(10_000)
        }
        assertTrue(uploaded.await(5, TimeUnit.SECONDS))
        assertTrue(chained.await(5, TimeUnit.SECONDS))
        assertTrue(checkNotNull(reportedId).isNotBlank())

        reporter.stop()
        assertSame(sentinel, Thread.getDefaultUncaughtExceptionHandler())
    }

    @Test
    fun stopRetiresTheHandlerWhileTheTelemetryWrapperStaysInstalledAndRestartDoesNotDuplicate() {
        val sentinelCrashes = LinkedBlockingQueue<Throwable>()
        val sentinel = Thread.UncaughtExceptionHandler { _, error -> sentinelCrashes.put(error) }
        Thread.setDefaultUncaughtExceptionHandler(sentinel)

        val uploads = AtomicInteger(0)
        val reports = AtomicInteger(0)
        val reporter =
            SentryCrashReporter("desktop", "3.2.0", isRelease = true) { _, _ ->
                uploads.incrementAndGet()
                true
            }
        reporter.start { _, _ -> reports.incrementAndGet() }

        // Performance telemetry wraps whichever handler is installed.
        val wrapped = Thread.getDefaultUncaughtExceptionHandler()
        val wrapperCrashes = AtomicInteger(0)
        val wrapper =
            Thread.UncaughtExceptionHandler { thread, error ->
                wrapperCrashes.incrementAndGet()
                wrapped?.uncaughtException(thread, error)
            }
        Thread.setDefaultUncaughtExceptionHandler(wrapper)

        reporter.stop()
        assertSame(wrapper, Thread.getDefaultUncaughtExceptionHandler())
        crashAndWait("while-stopped", sentinelCrashes)
        assertEquals(1, wrapperCrashes.get())
        assertEquals(0, reports.get())
        assertEquals(0, uploads.get())

        reporter.start { _, _ -> reports.incrementAndGet() }
        assertNotSame(wrapper, Thread.getDefaultUncaughtExceptionHandler())
        crashAndWait("after-restart", sentinelCrashes)
        assertEquals(2, wrapperCrashes.get())
        assertEquals(1, reports.get())
        assertEquals(1, uploads.get())

        reporter.stop()
        assertSame(wrapper, Thread.getDefaultUncaughtExceptionHandler())
        crashAndWait("after-second-stop", sentinelCrashes)
        assertEquals(3, wrapperCrashes.get())
        assertEquals(1, reports.get())
        assertEquals(1, uploads.get())
    }

    @Test
    fun stalledUploadIsCancelledAtTheSingleDeadlineAndReleasesItsConnection() {
        val server = ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))
        val accepted = CountDownLatch(1)
        val connectionClosed = CountDownLatch(1)
        val uploadFinished = CountDownLatch(1)
        val acceptor =
            Thread {
                try {
                    server.accept().use { socket ->
                        accepted.countDown()
                        try {
                            val input = socket.getInputStream()
                            while (input.read() != -1) {
                                // Drain the request until the client aborts at the deadline.
                            }
                        } catch (_: IOException) {
                            // The client disconnected at the deadline.
                        } finally {
                            connectionClosed.countDown()
                        }
                    }
                } catch (_: IOException) {
                    // Server closed during cleanup.
                }
            }.apply {
                isDaemon = true
                start()
            }
        try {
            val caller = Thread.currentThread()
            var uploadThread: Thread? = null
            var uploadResult: Boolean? = null
            val reporter =
                SentryCrashReporter("desktop", "3.2.0", isRelease = true) { _, body ->
                    uploadThread = Thread.currentThread()
                    try {
                        postToPostHog("http://127.0.0.1:${server.localPort}/batch/", body).also { uploadResult = it }
                    } finally {
                        uploadFinished.countDown()
                    }
                }
            val startedAt = System.nanoTime()
            reporter.report(IllegalStateException("stalled upload")) { _, _ -> }
            val elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startedAt)

            assertTrue(accepted.await(5, TimeUnit.SECONDS), "stalled server did not accept the request")
            assertTrue(uploadFinished.await(5, TimeUnit.SECONDS), "upload did not finish after the deadline")
            assertTrue(uploadThread != null && uploadThread !== caller, "upload must run off the caller thread")
            assertEquals(false, uploadResult)
            assertTrue(elapsedMs in 3_500..8_000, "report returned after ${elapsedMs}ms")
            assertTrue(connectionClosed.await(5, TimeUnit.SECONDS), "connection was not released at the deadline")
        } finally {
            runCatching { server.close() }
            acceptor.join(5_000)
        }
    }

    @Test
    fun negativeControls() {
        val reporterSource =
            File("src/commonJvmAndroidMain/kotlin/warlockfe/warlock3/compose/util/SentryCrashReporter.kt").readText()
        val iosSource = File("../iosApp/iosApp/iOSApp.swift").readText()
        assertFalse(reporterSource.contains("o4508437273378816.ingest.us.sentry.io"))
        assertFalse(iosSource.contains("o4508437273378816.ingest.us.sentry.io"))
        assertFalse(reporterSource.contains("io.sentry") || iosSource.contains("SentrySDK"))
        assertFalse(reporterSource.contains("phx_"))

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

        Thread { throw IllegalStateException("debug boom") }.also {
            it.start()
            it.join(5_000)
        }
        assertTrue(handled.await(5, TimeUnit.SECONDS))
        reporter.stop()
        assertSame(sentinel, Thread.getDefaultUncaughtExceptionHandler())
        assertFalse(sent)
    }

    private fun crashAndWait(
        message: String,
        seen: LinkedBlockingQueue<Throwable>,
    ) {
        val thread = Thread({ throw IllegalStateException(message) }, "crash-test-$message")
        thread.start()
        thread.join(10_000)
        assertTrue(seen.poll(5, TimeUnit.SECONDS) != null, "sentinel handler did not run for $message")
    }
}
