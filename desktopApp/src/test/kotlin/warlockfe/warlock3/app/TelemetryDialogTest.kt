package warlockfe.warlock3.app

import androidx.compose.foundation.layout.height
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.runComposeUiTest
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import warlockfe.warlock3.compose.ui.game.GroupHudColumn
import warlockfe.warlock3.compose.ui.game.GroupHudView
import warlockfe.warlock3.compose.ui.game.MAIN_WINDOW_NAME
import warlockfe.warlock3.compose.ui.window.InteractionProfiling
import warlockfe.warlock3.compose.ui.window.LazyListMeasuredScrollModel
import warlockfe.warlock3.compose.ui.window.applyScrollEvent
import warlockfe.warlock3.core.macro.ScrollEvent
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
            val buffer = TelemetryBatchRingBuffer(dir)
            val actions =
                TelemetryDialogActions(store, buffer, PostHogTelemetryClient(buffer, { store.preferences.value }, "test")) { null }
            actions.setPerformanceMetrics(true)
            assertEquals(TelemetryPreferences(performanceMetrics = true), store.preferences.value)
            assertEquals(TelemetryPreferences(performanceMetrics = true), TelemetryPreferencesStore(dir).preferences.value)
            actions.setInteractionTiming(true)
            actions.setSystemProfile(true)
            actions.setAttachDiagnostics(true)
            assertEquals(TelemetryPreferences(true, true, true, true), store.preferences.value)
            assertEquals(TelemetryPreferences(true, true, true, true), TelemetryPreferencesStore(dir).preferences.value)
        }

    @Test
    fun `preview shows the queued payload and deleting local data clears the ring buffer`() =
        withDir { dir ->
            val store = TelemetryPreferencesStore(dir)
            val buffer = TelemetryBatchRingBuffer(dir)
            val client = PostHogTelemetryClient(buffer, { TelemetryPreferences(interactionTiming = true) }, "test")
            client.recordInteraction("story_page_scroll", 12.5, 3)
            buffer.save("a", "{}")
            buffer.save("b", "{}")
            val actions = TelemetryDialogActions(store, buffer, client) { null }
            assertTrue(listOf("interaction_timing", "story_page_scroll", "\"item_count\": 3").all { it in actions.preview() })
            assertEquals(2, actions.localReportCount())
            assertEquals(0, actions.deleteLocalData())
            assertTrue(buffer.list().isEmpty())
        }

    @Test
    fun `bug report submission sends the summary and metrics but stays blocked for blank summaries`() =
        withDir { dir ->
            val store = TelemetryPreferencesStore(dir)
            val buffer = TelemetryBatchRingBuffer(dir)
            val flushed = CountDownLatch(1)
            val client =
                PostHogTelemetryClient(
                    buffer,
                    { store.preferences.value },
                    appRelease = "test",
                    transport = { _, _ ->
                        flushed.countDown()
                        true
                    },
                )
            val actions = TelemetryDialogActions(store, buffer, client) { Json.parseToJsonElement("""{"fps":60}""").jsonObject }
            assertFalse(actions.canSubmit("   "))
            assertFalse(actions.submit("   ", includeMetrics = true))
            assertTrue(events(actions.preview()).isEmpty())
            assertEquals(1L, flushed.count)
            assertTrue(actions.submit("  game froze  ", includeMetrics = true))
            assertTrue(flushed.await(5, TimeUnit.SECONDS))
            val report = events(buffer.read(buffer.list().single())).single { it.prop("event") == POSTHOG_BUG_REPORT_EVENT }
            val props = report.getValue("properties").jsonObject
            assertEquals("game froze", props.prop("summary"))
            assertEquals("60", props.getValue("metrics").jsonObject.prop("fps"))
            assertEquals("false", props.prop("\$process_person_profile"))
        }

    @OptIn(ExperimentalTestApi::class)
    @Test
    fun `ui interaction timing reaches the preview only after opting in`() =
        withDir { dir ->
            val store = TelemetryPreferencesStore(dir)
            val buffer = TelemetryBatchRingBuffer(dir)
            val client = PostHogTelemetryClient(buffer, { store.preferences.value }, appRelease = "test")
            val actions = TelemetryDialogActions(store, buffer, client) { null }

            fun rebuildPrefixes() =
                LazyListMeasuredScrollModel(LazyListState(), { 1 }, { it.toLong() }, { true }, mutableStateMapOf(0L to 20)).contentSize
            applyTelemetryPreferences(store.preferences.value, client)
            rebuildPrefixes()
            runComposeUiTest {
                val list = LazyListState()
                val columns = mutableStateOf(GroupHudColumn.defaultSet)
                setContent {
                    LazyColumn(Modifier.height(80.dp), state = list) { items(5) { BasicText("line $it", Modifier.height(20.dp)) } }
                    GroupHudView(emptyList(), columns.value, {}, {})
                }
                waitForIdle()
                runBlocking { list.applyScrollEvent(ScrollEvent.PAGE_DOWN, MAIN_WINDOW_NAME) }
                assertTrue(events(actions.preview()).isEmpty())
                store.update { it.copy(interactionTiming = true) }
                applyTelemetryPreferences(store.preferences.value, client)
                runOnIdle { columns.value = setOf(GroupHudColumn.HEALTH) }
                waitForIdle()
                runBlocking { list.applyScrollEvent(ScrollEvent.PAGE_DOWN, MAIN_WINDOW_NAME) }
                rebuildPrefixes()
                assertEquals(setOf("story_page_scroll", "prefix_sum_rebuild", "group_hud_recompose"), names(actions.preview()).toSet())
            }
        }
}
