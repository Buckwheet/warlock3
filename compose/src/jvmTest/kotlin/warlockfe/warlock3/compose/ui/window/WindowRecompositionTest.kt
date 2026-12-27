package warlockfe.warlock3.compose.ui.window

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.runComposeUiTest
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import warlockfe.warlock3.compose.util.HighlightIndex
import warlockfe.warlock3.core.text.StyleDefinition
import warlockfe.warlock3.core.text.StyledString
import warlockfe.warlock3.core.util.SoundPlayer
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

@OptIn(ExperimentalTestApi::class)
class WindowRecompositionTest {
    @Test
    fun `main window chrome does not recompose on line appends`() =
        runComposeUiTest {
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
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
                val uiState =
                    WindowUiState(
                        name = "main",
                        windowInfo = mutableStateOf(null),
                        style = StyleDefinition(),
                        data = StreamWindowData(stream),
                    )
                var tick by mutableIntStateOf(0)
                var surfaceCompositions = 0
                var headerCompositions = 0
                var listContainerCompositions = 0

                WindowFrameTelemetry.setEnabled(true)
                setContent {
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
                        defaultFontSize = 20.sp,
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
                        actionContextMenu = { _, _, _ -> },
                        panelContent = { _, _, _, _, _ -> },
                    )
                }
                waitForIdle()
                // Drain the telemetry of the initial composition so the append below is measured alone.
                WindowFrameTelemetry.drain { _, _, _, _, _, _ -> }
                surfaceCompositions = 0
                headerCompositions = 0
                listContainerCompositions = 0
                var mainRecomposes = 0

                runBlocking {
                    stream.appendLine(StyledString("unrelated appended line"))
                    workQueue.awaitFlushed()
                }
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
                runBlocking {
                    stream.appendPartial(StyledString("partial"), isPrompt = false)
                    workQueue.awaitFlushed()
                }
                waitUntil(timeoutMillis = 5_000) {
                    onAllNodesWithText("partial", useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty()
                }
                runBlocking {
                    stream.appendPartial(StyledString(" update"), isPrompt = false)
                    workQueue.awaitFlushed()
                }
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
                scope.cancel()
            }
        }
}
