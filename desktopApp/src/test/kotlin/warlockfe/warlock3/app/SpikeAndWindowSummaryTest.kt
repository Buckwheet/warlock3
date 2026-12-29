package warlockfe.warlock3.app

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.io.ByteArrayInputStream
import java.io.File
import java.nio.file.Files
import java.util.concurrent.atomic.AtomicReference
import java.util.zip.GZIPInputStream
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** #271: summaries for slow lines, full queues and windows. Every sink is in memory; nothing is sent. */
class SpikeAndWindowSummaryTest {
    private val prefs = TelemetryPreferences(performanceMetrics = true, interactionTiming = true, systemProfile = true)

    private fun withDir(block: (File) -> Unit) {
        val dir = Files.createTempDirectory("spike-window-summary-test").toFile()
        runCatching { block(dir) }.also { dir.deleteRecursively() }.getOrThrow()
    }

    private class Sink {
        val sent = mutableListOf<JsonObject>()
        val transport: suspend (String, ByteArray) -> Boolean = { _, body ->
            val batch =
                Json
                    .parseToJsonElement(
                        String(GZIPInputStream(ByteArrayInputStream(body)).readAllBytes()),
                    ).jsonObject
                    .getValue("batch")
            (batch as JsonArray).forEach { sent += it.jsonObject }
            true
        }
    }

    private fun client(
        dir: File,
        settings: () -> TelemetryPreferences = { prefs },
        sink: Sink? = null,
        now: () -> Long = System::currentTimeMillis,
        quotaFile: File? = null,
        scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO),
    ) = PostHogTelemetryClient(
        TelemetryBatchRingBuffer(File(dir, "batches")),
        settings,
        "1.2.3",
        transport = sink?.transport ?: { _, _ -> true },
        scope = scope,
        quotaFile = quotaFile,
        now = now,
    )

    private fun events(c: PostHogTelemetryClient): List<JsonObject> =
        (Json.parseToJsonElement(c.previewNextPayload()).jsonObject.getValue("batch") as JsonArray).map { it.jsonObject }

    private fun names(events: List<JsonObject>) = events.map { it.getValue("event").jsonPrimitive.content }

    private fun JsonObject.pr(key: String) = getValue(key).jsonPrimitive

    @Test
    fun `a thousand slow lines give one spike and one summary`() =
        withDir { dir ->
            val c = client(dir)
            repeat(1_000) { i -> c.recordStreamParseSpike(30.0 + (i % 50), 5 + (i % 20), 2) }
            val first = events(c).single { it.pr("event").content == "stream_parse_spike" }
            val firstProps = first.getValue("properties").jsonObject
            assertEquals(30.0, firstProps.pr("duration_ms").content.toDouble())
            c.flushSpikeSummary()
            val summaries = events(c).filter { it.pr("event").content == "spike_summary" }
            assertEquals(1, summaries.size)
            val row =
                (
                    summaries
                        .single()
                        .getValue("properties")
                        .jsonObject
                        .getValue("spikes") as JsonArray
                ).single().jsonObject
            assertEquals("stream_parse_spike", row.pr("name").content)
            assertEquals(999L, row.pr("count").content.toLong())
            assertEquals(79.0, row.pr("max_value").content.toDouble())
            // The largest number of highlight rules among the summed slow lines.
            assertEquals(24L, row.pr("items_max").content.toLong())
        }

    @Test
    fun `six equal stalls send one and six different stalls send five`() =
        withDir { dir ->
            val equal = client(dir)
            repeat(6) { i -> equal.recordUiStall(300.0 + i, true, false, listOf("com.example.Frame.tick")) }
            assertEquals(1, events(equal).count { it.pr("event").content == "ui_stall" })
            equal.flushSpikeSummary()
            val equalRow =
                (
                    events(
                        equal,
                    ).single { it.pr("event").content == "spike_summary" }.getValue("properties").jsonObject.getValue("spikes") as JsonArray
                ).single()
                    .jsonObject
            assertEquals("ui_stall", equalRow.pr("name").content)
            assertEquals(5L, equalRow.pr("count").content.toLong())
            assertEquals(305.0, equalRow.pr("max_value").content.toDouble())

            val different = client(File(dir, "different"))
            repeat(6) { i -> different.recordUiStall(300.0 + i, null, null, listOf("com.example.Frame$i")) }
            val stalls = events(different).filter { it.pr("event").content == "ui_stall" }
            assertEquals(5, stalls.size, "at most five stalls in a launch, one per different top frame")
            different.flushSpikeSummary()
            val differentRow =
                (
                    events(
                        different,
                    ).single { it.pr("event").content == "spike_summary" }.getValue("properties").jsonObject.getValue("spikes") as JsonArray
                ).single()
                    .jsonObject
            assertEquals(1L, differentRow.pr("count").content.toLong())
        }

    @Test
    fun `sixty windows give one event`() =
        withDir { dir ->
            val c = client(dir)
            repeat(60) { i -> c.recordWindowFrameMetrics("main", 10.0 + i, 20.0 + i, i, 100, 0) }
            assertEquals(emptyList(), events(c))
            c.flushWindowFrameMetrics()
            val event = events(c).single { it.pr("event").content == "window_frame_metrics" }
            val row = (event.getValue("properties").jsonObject.getValue("windows") as JsonArray).single().jsonObject
            assertEquals("main", row.pr("window_kind").content)
            assertEquals(60, row.pr("window_count").content.toInt())
            assertEquals(69.0, row.pr("frame_p95_ms").content.toDouble())
            assertEquals(79.0, row.pr("frame_max_ms").content.toDouble())
            assertEquals(1770L, row.pr("recompose_count").content.toLong())
            assertEquals(6000L, row.pr("line_count").content.toLong())
        }

    @Test
    fun `each switch turned off removes exactly its own events, also those that wait`() =
        withDir { dir ->
            val settings = AtomicReference(prefs)
            val c = client(dir, settings = { settings.get() })
            c.recordInteraction("group_hud_recompose", 3.0)
            c.flushInteractionSummary()
            c.recordStreamParseSpike(40.0, 12, 4)
            c.recordStreamParseSpike(60.0, 13, 4)
            c.flushSpikeSummary()
            c.recordWindowFrameMetrics("main", 10.0, 20.0, 5, 100, 0)
            c.flushWindowFrameMetrics()
            c.recordSessionHealth(60.0, 16.0, 100, 256, 5, 1, 2)
            c.recordSessionStart("jvm", 96)
            assertEquals(
                listOf(
                    "interaction_summary",
                    "stream_parse_spike",
                    "spike_summary",
                    "window_frame_metrics",
                    "session_health",
                    "app_session_start",
                ),
                names(events(c)),
            )

            // Interaction timing off: only the interaction summary goes, everything else waits on.
            settings.set(prefs.copy(interactionTiming = false))
            c.noteInteractionConsent()
            assertEquals(
                listOf("stream_parse_spike", "spike_summary", "window_frame_metrics", "session_health", "app_session_start"),
                names(events(c)),
            )

            // Performance off: its events go too — including the ones already waiting — while the
            // system-profile event stays.
            settings.set(TelemetryPreferences(interactionTiming = false, systemProfile = true))
            c.notePerformanceConsent()
            assertEquals(listOf("app_session_start"), names(events(c)))
        }

    @Test
    fun `a whole evening gives fewer than 50 events`() {
        withDir { dir ->
            val sink = Sink()
            var clock = 0L
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
            try {
                val c =
                    client(
                        dir,
                        sink = sink,
                        now = { clock },
                        quotaFile = File(dir, "quota"),
                        scope = scope,
                    )
                c.recordSessionStart("jvm", 96)
                c.recordAppStartup(1_200.0, 300.0)
                // Six hours, six characters redrawing five times a second, sixty windows on the
                // 15-minute tick, and two slow lines plus one full queue every half hour.
                repeat(6 * 3_600) { second ->
                    clock = second * 1_000L
                    repeat(6 * 5) { c.recordInteraction("group_hud_recompose", 3.0 + (second % 7)) }
                    if (second % 1_800 == 60) c.recordStreamParseSpike(40.0, 12, 4)
                    if (second % 1_800 == 120) c.recordStreamQueueBacklog(150)
                    if (second > 0 && second % 900 == 0) {
                        repeat(60) { w -> c.recordWindowFrameMetrics(KINDS[w % KINDS.size], 10.0, 20.0, 5, 100, 0) }
                    }
                }
                c.recordSessionEnd(cleanExit = true)
                runBlocking { c.flushAsync().join() }
                val events = sink.sent + events(c)
                assertTrue(
                    events.size < 50,
                    "a whole evening gave ${events.size} events: ${events.groupingBy { it.pr("event").content }.eachCount()}",
                )
                val end = events.single { it.pr("event").content == "app_session_end" }
                // The #268 cap never engaged: the evening fits under the launch limit by itself.
                assertFalse(end.getValue("properties").jsonObject.containsKey("dropped_events"))
                val counted = events.groupingBy { it.pr("event").content }.eachCount()
                assertTrue((counted["interaction_summary"] ?: 0) >= 5, "the hourly interaction summaries did not run")
                assertTrue((counted["window_frame_metrics"] ?: 0) >= 20, "the 15-minute window events did not run")
                assertTrue((counted["spike_summary"] ?: 0) >= 1, "the spike summaries did not run")
            } finally {
                scope.coroutineContext[kotlinx.coroutines.Job]?.cancel()
            }
        }
    }

    private companion object {
        val KINDS = listOf("main", "thoughts", "room", "group_hud", "panel", "other")
    }
}
