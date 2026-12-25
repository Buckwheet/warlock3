package warlockfe.warlock3.app

import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.runtime.mutableStateMapOf
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import warlockfe.warlock3.compose.ui.window.InteractionProfiling
import warlockfe.warlock3.compose.ui.window.LazyListMeasuredScrollModel
import java.io.File
import java.nio.file.Files
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class TelemetryDialogTest {
    @AfterTest
    fun resetProfiling() {
        InteractionProfiling.onInteraction = null
    }

    private fun withDir(block: (File) -> Unit) {
        val dir = Files.createTempDirectory("telemetry-dialog-test").toFile()
        try {
            block(dir)
        } finally {
            dir.deleteRecursively()
        }
    }

    private fun events(text: String) = (Json.parseToJsonElement(text).jsonObject.getValue("batch") as JsonArray).map { it.jsonObject }

    private fun JsonObject.prop(key: String) = getValue(key).jsonPrimitive.content

    private fun names(text: String) = events(text).map { it.getValue("properties").jsonObject.prop("name") }

    @Test
    fun `toggling preferences updates the store and persists immediately`() =
        withDir { dir ->
            val store = TelemetryPreferencesStore(dir)
            store.update { it.copy(performanceMetrics = true) }
            assertEquals(TelemetryPreferences(performanceMetrics = true), store.preferences.value)
            assertEquals(TelemetryPreferences(performanceMetrics = true), TelemetryPreferencesStore(dir).preferences.value)
            store.update { it.copy(interactionTiming = true, systemProfile = true, attachDiagnostics = true) }
            assertEquals(TelemetryPreferences(true, true, true, true), store.preferences.value)
            assertEquals(TelemetryPreferences(true, true, true, true), TelemetryPreferencesStore(dir).preferences.value)
        }

    @Test
    fun `preview shows the queued payload and deleting local data clears the ring buffer`() =
        withDir { dir ->
            val buffer = TelemetryBatchRingBuffer(dir)
            val client = PostHogTelemetryClient(buffer, { TelemetryPreferences(interactionTiming = true) }, "test")
            client.recordInteraction("story_page_scroll", 12.5, 3)
            buffer.save("a", "{}")
            buffer.save("b", "{}")
            assertTrue(listOf("interaction_timing", "story_page_scroll", "\"item_count\": 3").all { it in client.previewNextPayload() })
            assertEquals(2, localTelemetryCount(buffer))
            assertEquals(0, deleteLocalTelemetry(buffer))
            assertTrue(buffer.list().isEmpty())
        }

    @Test
    fun `bug report submission sends the summary and attaches a fresh sample but stays blocked for blank summaries`() =
        withDir { dir ->
            val store = TelemetryPreferencesStore(dir)
            val buffer = TelemetryBatchRingBuffer(dir)
            val flushed = CountDownLatch(1)
            val flush: suspend (String, ByteArray) -> Boolean = { _, _ ->
                flushed.countDown()
                true
            }
            val client = PostHogTelemetryClient(buffer, { store.preferences.value }, "test", transport = flush)
            val monitor = PerformanceMonitor()
            val samples = monitor.state.value.samples
            assertTrue(samples.isEmpty())
            val metrics = { telemetryMetricsJson(monitor, 2, 3, 1) }
            assertFalse(submitTelemetryBugReport(client, "   ", true, metrics))
            assertTrue(events(client.previewNextPayload()).isEmpty())
            assertEquals(1L, flushed.count)
            assertTrue(samples.isEmpty())
            assertTrue(submitTelemetryBugReport(client, "  game froze  ", true, metrics))
            assertTrue(flushed.await(5, TimeUnit.SECONDS))
            val report = events(buffer.read(buffer.list().single())).single { it.prop("event") == POSTHOG_BUG_REPORT_EVENT }
            val props = report.getValue("properties").jsonObject
            assertEquals("game froze", props.prop("summary"))
            val attached = props.getValue("metrics").jsonObject
            assertEquals(listOf("2", "3", "1"), listOf(attached.prop("windows"), attached.prop("tabs"), attached.prop("connected")))
            assertTrue(attached.containsKey("heapUsedMb"))
            assertEquals(1, monitor.state.value.samples.size)
            assertEquals("false", props.prop("\$process_person_profile"))
            assertEquals("true", props.prop("\$geoip_disable"))
        }

    @Test
    fun `ui interaction timing reaches the preview only after opting in`() =
        withDir { dir ->
            val store = TelemetryPreferencesStore(dir)
            val buffer = TelemetryBatchRingBuffer(dir)
            val client = PostHogTelemetryClient(buffer, { store.preferences.value }, appRelease = "test")

            fun rebuildPrefixes() =
                LazyListMeasuredScrollModel(LazyListState(), { 1 }, { it.toLong() }, { true }, mutableStateMapOf(0L to 20)).contentSize
            applyTelemetryPreferences(store.preferences.value, client)
            rebuildPrefixes()
            assertTrue(events(client.previewNextPayload()).isEmpty())
            store.update { it.copy(interactionTiming = true) }
            applyTelemetryPreferences(store.preferences.value, client)
            rebuildPrefixes()
            assertEquals(setOf("prefix_sum_rebuild"), names(client.previewNextPayload()).toSet())
        }
}
