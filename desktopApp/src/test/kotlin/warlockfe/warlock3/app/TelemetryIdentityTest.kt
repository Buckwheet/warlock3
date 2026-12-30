package warlockfe.warlock3.app

import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import warlockfe.warlock3.compose.crash.telemetryChannel
import java.io.File
import java.nio.file.Files
import java.util.zip.GZIPInputStream
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** #269: every message says which app it comes from. The sink is in memory; nothing is sent. */
class TelemetryIdentityTest {
    private val prefs = TelemetryPreferences(performanceMetrics = true, interactionTiming = true, systemProfile = true)

    private fun withDir(block: (File) -> Unit) {
        val dir = Files.createTempDirectory("telemetry-identity-test").toFile()
        runCatching { block(dir) }.also { dir.deleteRecursively() }.getOrThrow()
    }

    private fun gunzipText(bytes: ByteArray): String = GZIPInputStream(bytes.inputStream()).bufferedReader().use { it.readText() }

    private fun JsonObject.events() = (getValue("batch") as JsonArray).map { it.jsonObject }

    @Test
    fun `every public record function and the bug report carry the four app properties`() =
        withDir { dir ->
            val captured = mutableListOf<JsonObject>()
            val c =
                PostHogTelemetryClient(
                    TelemetryBatchRingBuffer(dir),
                    { prefs },
                    "1.2.3",
                    transport = { _, body ->
                        captured += Json.parseToJsonElement(gunzipText(body)).jsonObject
                        true
                    },
                )
            // One call each, past every threshold. A new public record function fails this test
            // until it is listed here, so no event can forget the four properties.
            val calls: Map<String, Array<Any?>> =
                mapOf(
                    "recordInteraction" to arrayOf("tab_switch", 5.0, 1),
                    "recordTabSwitch" to arrayOf(5.0, 2),
                    "recordWindowDragGap" to arrayOf(3.0),
                    "recordFindInWindow" to arrayOf(4.0, 10),
                    "recordUiStall" to arrayOf(300.0, true, false, listOf("a.b.C.d")),
                    "recordSessionHealth" to
                        arrayOf(60.0, 16.0, 100L, 512L, 5L, 1, 2, null, null, null, null, null, null, null, null, null, null, null),
                    "recordGcPauseSpike" to arrayOf(200L, 128L, 512L, 1, 500),
                    "recordWindowFrameMetrics" to arrayOf("main", 12.5, 30.0, 4, 100, 3),
                    "recordStreamParseSpike" to arrayOf(50.0, 2, 1),
                    "recordStreamQueueBacklog" to arrayOf(200),
                    "recordProxyHandoff" to arrayOf(100.0, 1, true, 5.0),
                    "recordAppStartup" to arrayOf(100.0, 20.0),
                    "recordUpdaterOutcome" to arrayOf(true, null),
                    "recordConnectionOutcome" to arrayOf("direct", true, true, null, 1.0),
                    "recordSessionStart" to arrayOf("jvm", 96),
                    "recordSessionEnd" to arrayOf(true),
                )
            val declared =
                PostHogTelemetryClient::class.java.methods
                    .filter { it.name.startsWith("record") && !it.name.contains('$') }
                    .map { it.name }
                    .toSet()
            assertEquals(calls.keys, declared, "a record function is not covered by this test")
            calls.forEach { (name, args) ->
                val method = PostHogTelemetryClient::class.java.methods.single { it.name == name && !it.name.contains('$') }
                method.invoke(c, *args)
            }
            // recordInteraction now feeds the summary instead of an event (#270); the summary is
            // one of the events checked here.
            c.flushInteractionSummary()
            c.submitBugReport("identity check")
            runBlocking { withTimeout(5_000) { c.flushAsync().join() } }
            val events = captured.flatMap { it.events() } + Json.parseToJsonElement(c.previewNextPayload()).jsonObject.events()
            val names = events.map { it.getValue("event").jsonPrimitive.content }
            assertTrue(names.contains(POSTHOG_BUG_REPORT_EVENT), "missing bug report among $names")
            // The four interaction functions (recordInteraction and its three named probes) are
            // summed into the single interaction_summary instead of one event each (#270).
            assertTrue(events.size >= calls.size - 3, "only ${events.size} events for ${calls.size} calls: $names")
            events.forEach { event ->
                val props = event.getValue("properties").jsonObject
                assertEquals("warlock3", props.getValue("app").jsonPrimitive.content, event.getValue("event").jsonPrimitive.content)
                assertEquals("1.2.3", props.getValue("app_release").jsonPrimitive.content)
                assertEquals("release", props.getValue("channel").jsonPrimitive.content)
                assertEquals("2", props.getValue("schema").jsonPrimitive.content)
            }
        }

    @Test
    fun `a dev version sends nothing at all`() =
        withDir { dir ->
            val sent = mutableListOf<String>()
            val c =
                PostHogTelemetryClient(
                    TelemetryBatchRingBuffer(dir),
                    { prefs },
                    "0.0.0-dev",
                    transport = { _, body ->
                        sent += gunzipText(body)
                        true
                    },
                )
            c.recordInteraction("tab_switch", 5.0, 1)
            c.recordSessionHealth(60.0, 16.0, 100L, 512L, 5L, 1, 2)
            c.recordSessionStart("jvm", 96)
            c.recordSessionEnd(cleanExit = true)
            c.submitBugReport("dev build")
            runBlocking { withTimeout(5_000) { c.flushAsync().join() } }
            assertEquals(emptyList(), sent)
            assertEquals(emptyList(), Json.parseToJsonElement(c.previewNextPayload()).jsonObject.events())
        }

    @Test
    fun `the channel comes from the version`() {
        assertEquals("release", telemetryChannel("3.1.0"))
        assertEquals("beta", telemetryChannel("3.1.0-beta.21"))
        assertEquals("beta", telemetryChannel("3.2.0-alpha.4"))
        assertEquals("beta", telemetryChannel("1.0.0-rc.2"))
        assertEquals("test", telemetryChannel("0.0.0-test"))
        assertEquals("dev", telemetryChannel("0.0.0-dev"))
        // An unrecognised version is not a dev version: it reports as release, as before #269.
        assertEquals("release", telemetryChannel("C:\\broken\\path"))
        assertEquals("release", telemetryChannel(""))
    }
}
