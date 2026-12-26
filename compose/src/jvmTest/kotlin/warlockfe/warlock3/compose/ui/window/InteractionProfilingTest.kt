package warlockfe.warlock3.compose.ui.window

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import warlockfe.warlock3.compose.util.HighlightIndex
import warlockfe.warlock3.core.text.StyleDefinition
import warlockfe.warlock3.core.text.StyledString
import warlockfe.warlock3.core.util.SoundPlayer
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class InteractionProfilingTest {
    @AfterTest
    fun reset() {
        InteractionProfiling.enabled = false
        InteractionProfiling.onInteraction = null
        WindowFrameTelemetry.setEnabled(false)
    }

    @Test
    fun disabledIsNoOpAndInFlightAcrossStopIsDropped() =
        runBlocking {
            val samples = mutableListOf<InteractionSample>()
            InteractionProfiling.onInteraction = { samples += it }
            assertEquals(7, InteractionProfiling.measure("story_page_scroll", 3) { 7 })
            assertTrue(samples.isEmpty())
            InteractionProfiling.enabled = true
            InteractionProfiling.measure("story_page_scroll", 42) {}
            assertEquals(InteractionSample("story_page_scroll", samples.single().durationMs, 42), samples.single())
            assertTrue(samples.single().durationMs >= 0.0)
            InteractionProfiling.onInteraction = null
            assertEquals(9, InteractionProfiling.measure("story_page_scroll", 5) { 9 })
            assertEquals(1, samples.size)
            samples.clear()
            InteractionProfiling.onInteraction = { samples += it }
            val entered = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            val held =
                launch {
                    InteractionProfiling.measure("story_page_scroll", 5) {
                        entered.complete(Unit)
                        release.await()
                    }
                }
            entered.await()
            InteractionProfiling.enabled = false
            InteractionProfiling.enabled = true
            release.complete(Unit)
            held.join()
            assertTrue(samples.isEmpty())
            InteractionProfiling.measure("story_page_scroll", 5) {}
            assertEquals(1, samples.size)
        }

    @Test
    fun prefixSumRebuildRecordsFirstReadCacheHitAndInvalidation() {
        InteractionProfiling.enabled = true
        val samples = mutableListOf<InteractionSample>()
        InteractionProfiling.onInteraction = { samples += it }
        val heights = mutableStateMapOf(0L to 20, 1L to 30)
        val model = LazyListMeasuredScrollModel(LazyListState(), { 3 }, { it.toLong() }, { true }, heights)
        assertEquals(75.0, model.contentSize)
        assertEquals(listOf("prefix_sum_rebuild" to 3), samples.map { it.name to it.itemCount })
        assertTrue(samples.single().durationMs >= 0.0)
        assertEquals(75.0, model.contentSize)
        assertEquals(1, samples.size)
        heights[0L] = 50
        Snapshot.sendApplyNotifications()
        assertEquals(120.0, model.contentSize)
        assertEquals(2, samples.size)
        assertEquals("prefix_sum_rebuild" to 3, samples.last().let { it.name to it.itemCount })
        model.recordHeight(2L, 25)
        Snapshot.sendApplyNotifications()
        assertEquals(105.0, model.contentSize)
        assertEquals(2, samples.size, "an incremental height update must not emit a rebuild sample")
    }

    @Test
    fun windowDragGapReportsUpdateGapsAndSkipsIdlePauses() {
        var now = 0L
        val tracker = WindowDragGapTracker(nowNanos = { now })
        val samples = mutableListOf<InteractionSample>()
        InteractionProfiling.enabled = true
        InteractionProfiling.onInteraction = { samples += it }
        tracker.onDragUpdate()
        assertTrue(samples.isEmpty())
        listOf(16L, 40L, 5_000L, 20L).forEach { ms ->
            now += ms * 1_000_000
            tracker.onDragUpdate()
        }
        assertEquals(listOf(16.0, 40.0, 20.0), samples.map { it.durationMs })
        assertTrue(samples.all { it.name == InteractionProfiling.WINDOW_DRAG_GAP && it.itemCount == 0 })
        tracker.reset()
        tracker.onDragUpdate()
        assertEquals(3, samples.size, "reset starts a new baseline")
    }

    @Test
    fun windowFrameTelemetryCollectsPerWindowUntilDrained() {
        WindowFrameTelemetry.recordRecompose("main", 10, 2)
        assertTrue(WindowFrameTelemetry.drain().isEmpty(), "recording while disabled is ignored")
        WindowFrameTelemetry.setEnabled(true)
        repeat(19) { WindowFrameTelemetry.recordFrame("main", 100, 5, (it + 1).toDouble()) }
        repeat(20) { WindowFrameTelemetry.recordRecompose("main", 200, 8) }
        WindowFrameTelemetry.recordFrame("main", 200, 8, 100.0)
        WindowFrameTelemetry.recordRecompose("thoughts", 20, 2)
        WindowFrameTelemetry.recordFrame("thoughts", 20, 2, 3.0)
        val drained = WindowFrameTelemetry.drain().associateBy { it.windowName }
        assertEquals(setOf("main", "thoughts"), drained.keys)
        assertEquals(WindowFrameMetrics("main", 19.0, 100.0, 20, 200, 8), drained.getValue("main"))
        assertEquals(WindowFrameMetrics("thoughts", 3.0, 3.0, 1, 20, 2), drained.getValue("thoughts"))
        assertTrue(WindowFrameTelemetry.drain().isEmpty())
        WindowFrameTelemetry.recordRecompose("room", 1, 0)
        WindowFrameTelemetry.setEnabled(false)
        WindowFrameTelemetry.setEnabled(true)
        assertTrue(WindowFrameTelemetry.drain().isEmpty(), "detaching must discard unflushed metrics")
    }

    @Test
    fun windowViewFramePathRecordsMetricsIncludingDrawing() {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val scene = ImageComposeScene(width = 300, height = 200, density = Density(1f))
        try {
            val workQueue = StreamWorkQueue(scope)
            val stream =
                ComposeTextStream(
                    id = "main",
                    maxLines = 100,
                    markLinks = false,
                    showImages = false,
                    showTimestamps = false,
                    suppressPrompts = false,
                    highlights = MutableStateFlow(HighlightIndex(emptyList())),
                    names = MutableStateFlow(emptyList()),
                    ignores = MutableStateFlow(emptyList()),
                    alterations = MutableStateFlow(emptyList()),
                    presets = MutableStateFlow(emptyMap()),
                    monoFont = MutableStateFlow(null),
                    soundPlayer =
                        object : SoundPlayer {
                            override suspend fun playSound(filename: String): String? = null
                        },
                    workQueue = workQueue,
                    scope = scope,
                )
            runBlocking {
                listOf("first", "second", "third").forEach {
                    stream.appendLine(StyledString(it), ignoreWhenBlank = false, showWhenClosed = null)
                }
                workQueue.awaitFlushed()
            }
            val uiState = WindowUiState("main", mutableStateOf(null), StyleDefinition(), data = StreamWindowData(stream))
            val drawDelayMs = 25L
            WindowFrameTelemetry.setEnabled(true)
            scene.setContent {
                WindowViewScaffold(
                    uiState = uiState,
                    canHide = false,
                    defaultStyle = StyleDefinition(),
                    isSelected = true,
                    openWindows = listOf("main"),
                    menuData = null,
                    onActionClick = { null },
                    onCloseClick = {},
                    onSelect = {},
                    onOpenWindowSettings = {},
                    clearStream = {},
                    defaultFontSize = 14.sp,
                    surface = { modifier, content -> Box(modifier) { content() } },
                    header = { _, _ -> },
                    listContainer = { _, _, content ->
                        Box(
                            Modifier.fillMaxSize().drawWithContent {
                                Thread.sleep(drawDelayMs)
                                drawContent()
                            },
                        ) { content() }
                    },
                    actionContextMenu = { _, _, _ -> },
                    panelContent = { _, _, _, _, _ -> },
                )
            }
            scene.render()
            scene.render()
            val metrics = WindowFrameTelemetry.drain().single { it.windowName == "main" }
            assertEquals(3, metrics.lineCount)
            assertTrue(metrics.recomposeCount >= 1)
            assertTrue(metrics.measuredHeightsCount >= 1)
            assertTrue(metrics.frameMaxMs >= drawDelayMs.toDouble(), "frame timing must include drawing")
            assertTrue(metrics.frameP95Ms > 0.0 && metrics.frameP95Ms <= metrics.frameMaxMs)
        } finally {
            scene.close()
            scope.cancel()
        }
    }
}
