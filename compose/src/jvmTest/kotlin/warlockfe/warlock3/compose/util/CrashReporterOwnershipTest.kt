package warlockfe.warlock3.compose.util

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.io.File
import java.io.FileInputStream
import java.net.ServerSocket
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit.SECONDS
import java.util.zip.GZIPInputStream
import kotlin.concurrent.thread
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertSame
import kotlin.test.assertTrue

class CrashReporterOwnershipTest {
    private val original = Thread.getDefaultUncaughtExceptionHandler()

    @AfterTest fun restoreHandler() = Thread.setDefaultUncaughtExceptionHandler(original)

    private fun gunzip(bytes: ByteArray) = GZIPInputStream(bytes.inputStream()).bufferedReader().use { it.readText() }

    @Test
    fun reportsAnAnonymousExceptionEventToPostHog() {
        val prevDone = CountDownLatch(1)
        val sentinel = Thread.UncaughtExceptionHandler { _, _ -> prevDone.countDown() }.also(Thread::setDefaultUncaughtExceptionHandler)
        var got: Pair<ByteArray, Thread>? = null
        var (id, json) = "" to ""
        val reporter =
            SentryCrashReporter("desktop", "3.2.0", true) { u, b ->
                assertTrue(u == POSTHOG_CRASH_ENDPOINT && json.isNotEmpty())
                got = b to Thread.currentThread()
                true
            }
        reporter.start { eid, j ->
            id = eid
            json = j
        }
        val msg = "cannot read \"/Users/a/Private Folder/secret.txt\" and 'C:\\Users\\a\\My Docs\\秘密.txt' " + "x".repeat(700)
        val crashing = thread { throw IllegalStateException(msg) }.apply { join(5_000) }
        assertTrue(prevDone.await(5, SECONDS))
        reporter.stop()
        assertSame(sentinel, Thread.getDefaultUncaughtExceptionHandler())
        val (body, uploadThread) = checkNotNull(got)
        assertTrue(uploadThread !== crashing && json == gunzip(body))
        val payload = Json.parseToJsonElement(json).jsonObject
        val event = (payload["batch"] as JsonArray).single().jsonObject
        val props = event.getValue("properties").jsonObject
        listOf(id, event["distinct_id"]!!.jsonPrimitive.content).forEach(UUID::fromString)
        val scrubbed = props["\$exception_message"]!!.jsonPrimitive.content
        val trace = props["\$exception_stack_trace"]!!.jsonPrimitive.content.lines()
        assertTrue(
            payload["api_key"]!!.jsonPrimitive.content == POSTHOG_CRASH_API_KEY &&
                event["event"]!!.jsonPrimitive.content == "\$exception" &&
                props["app_release"]!!.jsonPrimitive.content == "desktop@3.2.0" &&
                props["\$exception_type"]!!.jsonPrimitive.content == "java.lang.IllegalStateException" &&
                props["\$process_person_profile"] == JsonPrimitive(false) && props["\$geoip_disable"] == JsonPrimitive(true) &&
                scrubbed.length == 500 && scrubbed.startsWith("cannot read <path> and <path> ") &&
                trace.size in 1..30 && trace.first().matches(Regex("""[\w.$]+\.[\w$]+\([\w.$-]+:\d+\)""")),
        )
        val realErr = runCatching { FileInputStream("/Users/alice/Private Client Folder/secret notes.txt") }.exceptionOrNull()!!
        val secrets = "alice,Client,Folder,notes.txt,秘密,My Docs,secret.txt,Private,private/,/Users/a,C:\\Users\\a".split(',')
        for (err in listOf(null, realErr, IllegalStateException("open private/秘密.txt"))) {
            if (err != null) reporter.report(err) { _, j -> json = j }
            assertTrue(secrets.none { it in json || it in gunzip(checkNotNull(got).first) })
        }
    }

    @Test
    fun stalledUploadIsCancelledAtTheDeadlineAndReleasesWorkerAndSocket() {
        for (scheme in listOf("http", "https")) {
            ServerSocket(0).use { server ->
                val (rx, closed) = CountDownLatch(1) to CountDownLatch(1)
                thread(isDaemon = true) {
                    try {
                        server.accept().use { s ->
                            while (s.getInputStream().read() >= 0) rx.countDown()
                            closed.countDown()
                        }
                    } catch (_: Throwable) {
                    }
                }
                var upload: Pair<Thread, Boolean>? = null
                val url = "$scheme://127.0.0.1:${server.localPort}/batch/"
                val reporter =
                    SentryCrashReporter("desktop", "3.2.0", true) { _, b ->
                        upload = Thread.currentThread() to postToPostHog(url, b)
                        true
                    }
                val startNs = System.nanoTime()
                reporter.report(IllegalStateException("stalled $scheme")) { _, _ -> }
                val elapsedMs = (System.nanoTime() - startNs) / 1_000_000L
                val (worker, result) = checkNotNull(upload)
                assertTrue(rx.await(2, SECONDS) && !result && !worker.isAlive && elapsedMs in 3_500..5_000 && closed.await(2, SECONDS))
            }
        }
    }

    @Test
    fun negativeControls() {
        val src = "src/commonJvmAndroidMain/kotlin/warlockfe/warlock3/compose/util/SentryCrashReporter.kt"
        val text = File(src).readText() + File("../iosApp/iosApp/iOSApp.swift").readText()
        assertTrue(listOf("o4508437273378816.ingest.us.sentry.io", "io.sentry", "SentrySDK", "phx_").none { it in text })
        val handled = CountDownLatch(1)
        val sentinel = Thread.UncaughtExceptionHandler { _, _ -> handled.countDown() }.also(Thread::setDefaultUncaughtExceptionHandler)
        var sent = false
        SentryCrashReporter("desktop", "3.2.0", false) { _, _ -> true.also { sent = true } }.start { _, _ -> sent = true }
        assertSame(sentinel, Thread.getDefaultUncaughtExceptionHandler())
        thread { throw IllegalStateException("debug boom") }
        assertTrue(handled.await(5, SECONDS) && !sent)
    }
}
