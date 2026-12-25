package warlockfe.warlock3.app

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.io.File
import java.nio.file.Files
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class TelemetryDialogTest {
    private fun withDir(block: (File) -> Unit) {
        val dir = Files.createTempDirectory("telemetry-dialog-test").toFile()
        try {
            block(dir)
        } finally {
            dir.deleteRecursively()
        }
    }

    private fun client(
        buffer: TelemetryBatchRingBuffer,
        preferences: () -> TelemetryPreferences,
        transport: suspend (String, ByteArray) -> Boolean = { _, _ -> true },
    ) = PostHogTelemetryClient(buffer, preferences, appRelease = "test", transport = transport)

    private fun events(text: String) = (Json.parseToJsonElement(text).jsonObject.getValue("batch") as JsonArray).map { it.jsonObject }

    @Test
    fun `toggling preferences updates the store and persists immediately`() =
        withDir { dir ->
            val store = TelemetryPreferencesStore(dir)
            val buffer = TelemetryBatchRingBuffer(dir)
            val actions = TelemetryDialogActions(store, buffer, client(buffer, { store.preferences.value }), { null })
            val steps =
                listOf(
                    { actions.setPerformanceMetrics(true) } to TelemetryPreferences(performanceMetrics = true),
                    { actions.setInteractionTiming(true) } to
                        TelemetryPreferences(performanceMetrics = true, interactionTiming = true),
                    { actions.setSystemProfile(true) } to
                        TelemetryPreferences(performanceMetrics = true, interactionTiming = true, systemProfile = true),
                    { actions.setAttachDiagnostics(true) } to TelemetryPreferences(true, true, true, true),
                )
            for ((apply, expected) in steps) {
                apply()
                assertEquals(expected, store.preferences.value)
                assertEquals(expected, TelemetryPreferencesStore(dir).preferences.value)
            }
        }

    @Test
    fun `preview shows the queued payload and deleting local data clears the ring buffer`() =
        withDir { dir ->
            val store = TelemetryPreferencesStore(dir)
            val buffer = TelemetryBatchRingBuffer(dir)
            val client = client(buffer, { TelemetryPreferences(interactionTiming = true) })
            client.recordInteraction("story_page_scroll", 12.5, 3)
            buffer.save("a", "{}")
            buffer.save("b", "{}")
            val actions = TelemetryDialogActions(store, buffer, client, { null })
            val event = events(actions.preview()).single()
            assertEquals("interaction_timing", event.getValue("event").jsonPrimitive.content)
            val props = event.getValue("properties").jsonObject
            assertEquals("story_page_scroll", props.getValue("name").jsonPrimitive.content)
            assertEquals("3", props.getValue("item_count").jsonPrimitive.content)
            assertEquals(2, actions.localReportCount())
            assertEquals(0, actions.deleteLocalData())
            assertTrue(buffer.list().isEmpty())
            assertEquals(0, actions.localReportCount())
        }

    @Test
    fun `bug report submission sends the summary and metrics but stays blocked for blank summaries`() =
        withDir { dir ->
            val store = TelemetryPreferencesStore(dir)
            val buffer = TelemetryBatchRingBuffer(dir)
            val flushed = CountDownLatch(1)
            val client =
                client(buffer, { store.preferences.value }) { _, _ ->
                    flushed.countDown()
                    true
                }
            val metrics: JsonObject = Json.parseToJsonElement("""{"fps":60}""").jsonObject
            val actions = TelemetryDialogActions(store, buffer, client, { metrics })
            assertFalse(actions.canSubmit("   "))
            assertFalse(actions.submit("   ", includeMetrics = true))
            assertTrue(buffer.list().isEmpty())
            assertTrue(events(actions.preview()).isEmpty())
            assertEquals(1L, flushed.count)
            assertTrue(actions.canSubmit("game froze"))
            assertTrue(actions.submit("  game froze  ", includeMetrics = true))
            assertTrue(flushed.await(5, TimeUnit.SECONDS))
            val props =
                events(buffer.read(buffer.list().single()))
                    .single { it.getValue("event").jsonPrimitive.content == POSTHOG_BUG_REPORT_EVENT }
                    .getValue("properties")
                    .jsonObject
            assertEquals("game froze", props.getValue("summary").jsonPrimitive.content)
            assertEquals(
                "60",
                props
                    .getValue("metrics")
                    .jsonObject
                    .getValue("fps")
                    .jsonPrimitive.content,
            )
            assertEquals("false", props.getValue("\$process_person_profile").jsonPrimitive.content)
        }

    @Test
    fun `the Help menu offers telemetry only when it is configured`() {
        var opened = 0
        val menu = helpMenu(showUpdates = {}, toggleAbout = {}, showTelemetry = { opened++ })
        val item = menu.items.filterIsInstance<AppMenuItem>().single { it.label == "Telemetry & Bug Reporting..." }
        item.onClick()
        assertEquals(1, opened)
        val hidden = helpMenu(showUpdates = {}, toggleAbout = {})
        assertTrue(hidden.items.filterIsInstance<AppMenuItem>().none { it.label.startsWith("Telemetry") })
    }
}
