package warlockfe.warlock3.compose.ui.window

import androidx.compose.foundation.MutatePriority
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.InternalComposeTracingApi
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.tooling.RecompositionTracer
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.runComposeUiTest
import androidx.compose.ui.unit.dp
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
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

@OptIn(ExperimentalTestApi::class, InternalComposeTracingApi::class)
class WindowRecompositionTest {
    private class Fixture(
        maxLines: Int = 200,
    ) {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        private val workQueue = StreamWorkQueue(scope)
        val stream =
            ComposeTextStream(
                id = "main",
                maxLines = maxLines,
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
        val uiState =
            WindowUiState(
                name = "main",
                windowInfo = mutableStateOf(null),
                style = StyleDefinition(),
                data = StreamWindowData(stream),
            )

        fun append(vararg texts: String) =
            flush {
                texts.forEach { stream.appendLine(StyledString(it)) }
            }

        fun appendPartial(text: String) =
            flush {
                stream.appendPartial(StyledString(text), isPrompt = false)
            }

        fun clear() = flush { stream.clear() }

        private fun flush(block: suspend () -> Unit) =
            runBlocking {
                block()
                workQueue.awaitFlushed()
            }

        fun close() = scope.cancel()
    }

    @Composable
    private fun TestWindow(
        fixture: Fixture,
        scrollState: LazyListState = rememberLazyListState(),
        surface: @Composable (Modifier, @Composable () -> Unit) -> Unit = { modifier, content ->
            Box(modifier) { content() }
        },
        header: @Composable (String, () -> Unit) -> Unit = { _, _ -> },
        listContainer: @Composable (LazyListState, LazyListMeasuredScrollModel, @Composable () -> Unit) -> Unit =
            { _, _, content -> Box(Modifier.fillMaxSize()) { content() } },
    ) {
        WindowViewScaffold(
            uiState = fixture.uiState,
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
            defaultFontSize = 20.sp,
            scrollState = scrollState,
            surface = surface,
            header = header,
            listContainer = listContainer,
            actionContextMenu = { _, _, _ -> },
            panelContent = { _, _, _, _, _ -> },
        )
    }

    private class ScrollbarRecompositionProbe : RecompositionTracer.TraceCollector {
        val scrollbarFlows =
            java.util.concurrent.ConcurrentHashMap
                .newKeySet<Long>()
        var recompositions = 0

        override fun beginSection(
            sectionName: String,
            flowIds: List<Long>,
        ) {
            if (flowIds.any { it in scrollbarFlows }) recompositions++
        }

        override fun endSection() {}

        override fun instantEvent(
            sectionName: String,
            stackTrace: List<StackTraceElement>,
            id: Int,
            flowIds: List<Long>,
        ) {
            if (stackTrace.any { it.fileName == "WindowView.jvm.kt" }) scrollbarFlows += flowIds
        }

        override fun isEnabled() = true
    }

    @Test
    fun `main window chrome does not recompose on line appends`() =
        runComposeUiTest {
            val fixture = Fixture()
            try {
                var tick by mutableIntStateOf(0)
                var surfaceCompositions = 0
                var headerCompositions = 0
                var listContainerCompositions = 0
                WindowFrameTelemetry.setEnabled(true)
                setContent {
                    TestWindow(
                        fixture = fixture,
                        surface = { modifier, content ->
                            tick
                            surfaceCompositions++
                            Box(modifier) { content() }
                        },
                        header = { _, _ ->
                            tick
                            headerCompositions++
                            Box(Modifier.height(24.dp))
                        },
                        listContainer = { _, _, content ->
                            tick
                            listContainerCompositions++
                            Box(Modifier.fillMaxSize()) { content() }
                        },
                    )
                }
                waitForIdle()
                // Drain the telemetry of the initial composition so the append below is measured alone.
                WindowFrameTelemetry.drain { _, _, _, _, _, _ -> }
                surfaceCompositions = 0
                headerCompositions = 0
                listContainerCompositions = 0
                var mainRecomposes = 0
                fixture.append("unrelated appended line")
                waitUntil(timeoutMillis = 5_000) {
                    onAllNodesWithText("unrelated appended line", useUnmergedTree = true)
                        .fetchSemanticsNodes()
                        .isNotEmpty()
                }
                waitForIdle()
                WindowFrameTelemetry.drain { name, _, _, recomposes, _, _ ->
                    if (name == "main") mainRecomposes = recomposes
                }
                // The new line reached the list, but only the list's own scope recomposed: the
                // window chrome (surface, header, scroll container) and the WindowViewContent
                // scope the frame metric counts stayed put.
                assertEquals(0, mainRecomposes, "appending a line recomposed the window body")
                assertEquals(0, surfaceCompositions, "surface slot recomposed on a line append")
                assertEquals(0, headerCompositions, "header slot recomposed on a line append")
                assertEquals(0, listContainerCompositions, "list container recomposed on a line append")
                // A partial-line update replaces the row without changing the count; the list still
                // re-renders the row's new text, and still leaves the chrome alone.
                fixture.appendPartial("partial")
                waitUntil(timeoutMillis = 5_000) {
                    onAllNodesWithText("partial", useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty()
                }
                fixture.appendPartial(" update")
                waitUntil(timeoutMillis = 5_000) {
                    onAllNodesWithText("partial update", useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty()
                }
                waitForIdle()
                WindowFrameTelemetry.drain { name, _, _, recomposes, _, _ ->
                    if (name == "main") mainRecomposes = recomposes
                }
                assertEquals(0, mainRecomposes, "updating a line recomposed the window body")
                assertEquals(0, surfaceCompositions, "surface slot recomposed on a line update")
                assertEquals(0, headerCompositions, "header slot recomposed on a line update")
                assertEquals(0, listContainerCompositions, "list container recomposed on a line update")
                // Negative control: an input the chrome actually reads still recomposes it, so the
                // counters above are live rather than stuck.
                runOnUiThread { tick++ }
                waitForIdle()
                assertTrue(surfaceCompositions > 0, "surface slot should observe a state it reads")
                assertTrue(headerCompositions > 0, "header slot should observe a state it reads")
                assertTrue(listContainerCompositions > 0, "list container should observe a state it reads")
            } finally {
                WindowFrameTelemetry.setEnabled(false)
                fixture.close()
            }
        }

    @Test
    fun `desktop scrollbar stays quiet while following survives an interrupted scroll`() =
        runComposeUiTest {
            val fixture = Fixture()
            val probe = ScrollbarRecompositionProbe()
            val tracing = RecompositionTracer(probe).installTracing(Dispatchers.Unconfined)
            try {
                val scrollState = LazyListState()
                setContent {
                    TestWindow(
                        fixture = fixture,
                        scrollState = scrollState,
                        listContainer = { _, heightModel, content ->
                            DesktopWindowListContainer(heightModel, content)
                        },
                    )
                }
                fixture.append(*Array(80) { "line $it" })
                waitUntil(timeoutMillis = 5_000) {
                    onAllNodesWithText("line 79", useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty() &&
                        !scrollState.canScrollForward
                }
                assertTrue(probe.scrollbarFlows.isNotEmpty(), "probe should identify the desktop scrollbar's state reads")
                probe.recompositions = 0
                val held = CompletableDeferred<Unit>()
                val release = CompletableDeferred<Unit>()
                val userScroll =
                    fixture.scope.launch {
                        scrollState.scroll(MutatePriority.UserInput) {
                            held.complete(Unit)
                            release.await()
                        }
                    }
                runBlocking { held.await() }
                // The higher-priority user mutation cancels the follow scroll issued for this line.
                fixture.append("while scrolling")
                waitForIdle()
                mainClock.advanceTimeByFrame()
                waitForIdle()
                release.complete(Unit)
                runBlocking { userScroll.join() }
                fixture.append("after interruption")
                waitUntil(timeoutMillis = 5_000) {
                    onAllNodesWithText("after interruption", useUnmergedTree = true)
                        .fetchSemanticsNodes()
                        .isNotEmpty()
                }
                assertEquals(0, probe.recompositions, "appending to a scrollable desktop list recomposed the scrollbar")
                // Negative control: shrinking the list to fit flips the state the scrollbar reads.
                fixture.clear()
                waitUntil(timeoutMillis = 5_000) {
                    onAllNodesWithText("after interruption", useUnmergedTree = true).fetchSemanticsNodes().isEmpty()
                }
                assertTrue(probe.recompositions > 0, "the probe should observe a recomposition of the scrollbar")
            } finally {
                tracing.cancel()
                fixture.close()
            }
        }
}
