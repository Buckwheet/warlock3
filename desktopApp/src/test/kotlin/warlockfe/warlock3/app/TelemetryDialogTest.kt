package warlockfe.warlock3.app

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.test.runComposeUiTest
import androidx.compose.ui.unit.dp
import androidx.room3.Room
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withContext
import kotlinx.io.files.Path
import kotlinx.io.files.SystemFileSystem
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import warlockfe.warlock3.compose.AppContainer
import warlockfe.warlock3.compose.AppPlatform
import warlockfe.warlock3.compose.crash.CrashReporter
import warlockfe.warlock3.compose.crash.CrashReporting
import warlockfe.warlock3.compose.crash.CrashReportingText
import warlockfe.warlock3.compose.desktop.theme.WarlockDesktopTheme
import warlockfe.warlock3.compose.ui.settings.SettingsPage
import warlockfe.warlock3.compose.ui.window.InteractionProfiling
import warlockfe.warlock3.compose.ui.window.LazyListMeasuredScrollModel
import warlockfe.warlock3.core.prefs.PrefsDatabase
import warlockfe.warlock3.core.prefs.PrefsDatabaseConstructor
import warlockfe.warlock3.core.util.SoundPlayer
import warlockfe.warlock3.core.util.WarlockDirs
import java.io.File
import java.nio.file.Files
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

@OptIn(ExperimentalTestApi::class)
class TelemetryDialogTest {
    @AfterTest
    fun resetProfiling() {
        InteractionProfiling.enabled = false
        InteractionProfiling.onInteraction = null
    }

    private fun JsonObject.prop(key: String) = getValue(key).jsonPrimitive.content

    private fun ComposeUiTest.click(text: String) {
        onNodeWithText(text).performScrollTo().performClick()
        waitForIdle()
    }

    private fun testDialog(
        transport: suspend (String, ByteArray) -> Boolean = { _, _ -> true },
        seed: (TelemetryBatchRingBuffer) -> Unit = {},
        metricsJson: () -> JsonElement? = { null },
        onClose: () -> Unit = {},
        extra: @Composable (TelemetryPreferencesStore, PostHogTelemetryClient) -> Unit = { _, _ -> },
        block: ComposeUiTest.(File, TelemetryPreferencesStore, TelemetryBatchRingBuffer, PostHogTelemetryClient) -> Unit,
    ) {
        val dir = Files.createTempDirectory("telemetry-dialog-test").toFile()
        try {
            val store = TelemetryPreferencesStore(dir)
            val buffer = TelemetryBatchRingBuffer(dir).also(seed)
            val client =
                PostHogTelemetryClient(buffer, { store.preferences.value }, "test", transport = transport, preferenceLock = store.lock)
            runComposeUiTest {
                setContent {
                    extra(store, client)
                    TelemetryDialog(
                        TelemetryServices(store, buffer, client),
                        onClose,
                        host = { content -> WarlockDesktopTheme(isDark = false) { Box(Modifier.size(640.dp, 720.dp)) { content() } } },
                        metricsJson = metricsJson,
                    )
                }
                block(dir, store, buffer, client)
            }
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun `crash reports settings page is titled for crash reports and telemetry`() {
        assertEquals("Crash & telemetry", SettingsPage.CrashReports.title)
        assertTrue(CrashReportingText.NOTICE_BODY.contains("Settings > Crash & telemetry"))
    }

    @Test
    fun `telemetry controls render in the settings dialog's crash reports page`() {
        var database: PrefsDatabase? = null
        val dir = Files.createTempDirectory("telemetry-settings-slot-test").toFile()
        val dirs = WarlockDirs(dir.path, dir.resolve("data").path, dir.resolve("config").path, dir.resolve("logs").path)
        try {
            androidx.compose.ui.test.v2.runComposeUiTest {
                Dispatchers.setMain(Dispatchers.Unconfined)
                val store = TelemetryPreferencesStore(dir)
                val buffer = TelemetryBatchRingBuffer(dir)
                val client = PostHogTelemetryClient(buffer, { store.preferences.value }, "test")
                val container =
                    AppContainer.open(
                        AppPlatform(
                            dirs,
                            SystemFileSystem,
                            object : SoundPlayer {
                                override suspend fun playSound(filename: String): String? = null
                            },
                            { throw UnsupportedOperationException() },
                            CrashReporting(
                                dir.resolve("config").absolutePath,
                                dir.resolve("data").absolutePath,
                                SystemFileSystem,
                                object : CrashReporter {
                                    override fun start(onReport: (eventId: String, json: String) -> Unit) = Unit

                                    override fun stop() = Unit
                                },
                                Dispatchers.Unconfined,
                            ),
                        ),
                        Path(dir.absolutePath),
                        { filename ->
                            Room.databaseBuilder<PrefsDatabase>(name = filename) {
                                PrefsDatabaseConstructor.initialize().also { database = it }
                            }
                        },
                    )
                try {
                    setContent {
                        SettingsDialog(
                            currentCharacter = null,
                            settingsViewModelFactory = container.settingsViewModelFactory,
                            crashReporting = container.crashReporting,
                            closeDialog = {},
                            initialPage = SettingsPage.CrashReports,
                            telemetryContent = { TelemetryControlsContent(TelemetryServices(store, buffer, client)) },
                            host = { content -> WarlockDesktopTheme(isDark = false) { Box(Modifier.size(900.dp, 650.dp)) { content() } } },
                        )
                    }
                    waitForIdle()
                    onNodeWithText(CrashReportingText.SETTING_LABEL).assertIsDisplayed()
                    onNodeWithText("Crash & telemetry").assertIsDisplayed()
                    click("Performance & Lag Metrics")
                    onNodeWithText("Report a Bug").performScrollTo().assertIsDisplayed()
                    assertEquals(TelemetryPreferences(performanceMetrics = true), store.preferences.value)
                } finally {
                    withContext(NonCancellable) {
                        container.externalScope.coroutineContext[Job]?.cancelAndJoin()
                        container.close()
                    }
                }
            }
        } finally {
            database?.close()
            Dispatchers.resetMain()
            dir.deleteRecursively()
        }
    }

    @Test
    fun `toggling preferences in the dialog updates the store and persists immediately`() =
        testDialog { dir, store, _, _ ->
            onNodeWithText("process_person_profile: false", substring = true).assertIsDisplayed()
            onNodeWithText("discards client IP", substring = true).assertDoesNotExist()
            val toggles =
                listOf("Performance & Lag Metrics", "UI Interaction Timing", "System & Hardware Profile", "Auto-Attach Diagnostic Bundles")
            toggles.forEach { click(it) }
            assertEquals(TelemetryPreferences(true, true, true, true), store.preferences.value)
            assertEquals(TelemetryPreferences(true, true, true, true), TelemetryPreferencesStore(dir).preferences.value)
            click("Performance & Lag Metrics")
            assertEquals(TelemetryPreferences(false, true, true, true), TelemetryPreferencesStore(dir).preferences.value)
        }

    @Test
    fun `preview displays queued payload and delete local data clears the ring buffer`() =
        testDialog(seed = { listOf("a", "b").forEach { id -> it.save(id, "{}") } }) { _, _, buffer, client ->
            click("UI Interaction Timing")
            client.recordInteraction("story_page_scroll", 12.5, 3)
            click("Preview Next Payload")
            onNodeWithText("\"item_count\": 3", substring = true).assertIsDisplayed()
            onNodeWithText("story_page_scroll", substring = true).assertIsDisplayed()
            onNodeWithText("Local Reports: 2").performScrollTo().assertIsDisplayed()
            click("Delete Local Data")
            onNodeWithText("Local Reports: 0").assertIsDisplayed()
            assertTrue(buffer.list().isEmpty())
        }

    @Test
    fun `send button stays disabled for blank summaries and submits valid bug reports`() {
        val flushed = CountDownLatch(1)
        val monitor = PerformanceMonitor()
        var closed = false
        testDialog({ _, _ -> flushed.countDown().let { false } }, metricsJson = { telemetryMetricsJson(monitor, 2, 3, 1) }, onClose = {
            closed =
                true
        }) { _, _, buffer, _ ->
            onNodeWithText("Send Bug Report").performScrollTo().assertIsNotEnabled()
            onNode(hasSetTextAction()).performScrollTo().performTextInput("   ")
            click("Attach scrubbed performance metrics")
            onNodeWithText("Send Bug Report").assertIsNotEnabled()
            assertEquals(1L, flushed.count)
            assertEquals(0, monitor.state.value.samples.size)
            onNode(hasSetTextAction()).performScrollTo().performTextReplacement("  game froze  ")
            waitForIdle()
            onNodeWithText("Send Bug Report").assertIsEnabled().performClick()
            assertTrue(flushed.await(5, TimeUnit.SECONDS))
            waitForIdle()
            onNodeWithText("Local Reports: 1").performScrollTo().assertIsDisplayed()
            click("Close")
            assertTrue(closed)
            val batch = Json.parseToJsonElement(buffer.read(buffer.list().single())).jsonObject.getValue("batch") as JsonArray
            val report = batch.first { it.jsonObject.prop("event") == POSTHOG_BUG_REPORT_EVENT }.jsonObject
            val props = report.getValue("properties").jsonObject
            assertEquals("game froze", props.prop("summary"))
            val attached = props.getValue("metrics").jsonObject
            assertEquals(listOf("2", "3", "1"), listOf(attached.prop("windows"), attached.prop("tabs"), attached.prop("connected")))
            assertTrue(attached.containsKey("heapUsedMb"))
            assertEquals(1, monitor.state.value.samples.size)
            assertEquals("false", props.prop("\$process_person_profile"))
            assertEquals("true", props.prop("\$geoip_disable"))
        }
    }

    @Test
    fun `ui interaction timing reaches the preview only after opting in`() {
        val monitor = PerformanceMonitor().apply { setEnabled(true) }
        val cleanups = mutableListOf<() -> Unit>()
        registerPerformanceMonitor(monitor, cleanups)

        fun rebuildPrefixes() =
            LazyListMeasuredScrollModel(LazyListState(), { 1 }, { it.toLong() }, { true }, mutableStateMapOf(0L to 20)).contentSize
        testDialog(extra = { store, client ->
            LaunchedEffect(store) { store.preferences.collect { applyTelemetryPreferences(it, client, monitor) } }
        }) { _, _, _, client ->
            try {
                rebuildPrefixes()
                monitor.flushInteractions()
                assertTrue(
                    monitor.state.value.interactionSummaries
                        .containsKey("prefix_sum_rebuild"),
                )
                click("Preview Next Payload")
                onNodeWithText("\"batch\": []", substring = true).assertIsDisplayed()
                monitor.setEnabled(false)
                click("UI Interaction Timing")
                monitor.setEnabled(true)
                monitor.setEnabled(false)
                assertTrue(InteractionProfiling.enabled)
                rebuildPrefixes()
                click("Preview Next Payload")
                onNodeWithText("prefix_sum_rebuild", substring = true).assertIsDisplayed()
            } finally {
                cleanups.forEach { it() }
                applyTelemetryPreferences(TelemetryPreferences(), client, monitor)
                assertFalse(InteractionProfiling.enabled)
                assertNull(InteractionProfiling.onInteraction)
            }
        }
    }
}
