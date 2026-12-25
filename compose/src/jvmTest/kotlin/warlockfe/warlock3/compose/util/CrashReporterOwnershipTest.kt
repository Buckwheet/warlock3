package warlockfe.warlock3.compose.util

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.io.ByteArrayInputStream
import java.io.File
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
        var url: String? = null
        var body: ByteArray? = null
        var report: Pair<String, String>? = null
        val order = mutableListOf<String>()
        val reporter =
            SentryCrashReporter("desktop", "3.2.0", isRelease = true) { u, b ->
                order += "upload"
                url = u
                body = b
                true
            }
        val message = "cannot read /Users/alice/private/secret.txt or C:\\Users\\alice\\secret.txt " + "x".repeat(700)
        reporter.report(IllegalStateException(message)) { id, json ->
            order += "report"
            report = id to json
        }

        assertEquals("https://us.i.posthog.com/batch/", url)
        assertEquals(listOf("report", "upload"), order)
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
        assertFalse(scrubbed.contains("/Users/alice") || scrubbed.contains("C:\\Users\\alice"))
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
            it.join(5_000)
        }
        assertTrue(uploaded.await(5, TimeUnit.SECONDS))
        assertTrue(chained.await(5, TimeUnit.SECONDS))
        assertTrue(checkNotNull(reportedId).isNotBlank())

        reporter.stop()
        assertSame(sentinel, Thread.getDefaultUncaughtExceptionHandler())
    }

    @Test
    fun negativeControls() {
        val reporterSource =
            File("src/commonJvmAndroidMain/kotlin/warlockfe/warlock3/compose/util/SentryCrashReporter.kt").readText()
        val iosSource = File("../iosApp/iosApp/iOSApp.swift").readText()
        assertFalse(reporterSource.contains("o4508437273378816.ingest.us.sentry.io"))
        assertFalse(iosSource.contains("o4508437273378816.ingest.us.sentry.io"))
        assertFalse(reporterSource.contains("io.sentry") || iosSource.contains("SentrySDK"))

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
}
