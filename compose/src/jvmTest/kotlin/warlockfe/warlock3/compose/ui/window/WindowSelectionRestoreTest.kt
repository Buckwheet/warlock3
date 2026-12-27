package warlockfe.warlock3.compose.ui.window

import androidx.compose.foundation.MutatePriority
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.LocalSaveableStateRegistry
import androidx.compose.runtime.saveable.SaveableStateRegistry
import androidx.compose.runtime.setValue
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.runComposeUiTest
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import warlockfe.warlock3.compose.util.HighlightIndex
import warlockfe.warlock3.core.text.StyleDefinition
import warlockfe.warlock3.core.text.StyledString
import warlockfe.warlock3.core.util.SoundPlayer
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * Docking keeps each panel's content in a `SaveableStateProvider`, so moving, re-docking or switching
 * the tab of a window saves its saveable state and restores it when the window composes again. A
 * selection saved there comes back in a container that has not been laid out yet, and if it spans
 * rows, `SelectionContainer` asks for the container's coordinates during that first composition:
 * `IllegalArgumentException: null coordinates`, from the composition, which the uncaught handler
 * turns into a dead client. Even without the throw it would be anchored in selectable ids and
 * offsets of rows that have since changed.
 *
 * Nothing clears a selection on its way out of the composition unless focus leaves or a pinned row
 * is disposed, and a fuzzer found a window that hid with neither, then threw on coming back. Rather
 * than pin that sequence, this pins the property that rules it out, on the real window view: nothing
 * it offers the saveable state registry is a saved selection, so there is nothing to restore.
 */
class WindowSelectionRestoreTest {
    @Test
    fun theWindowViewDoesNotSaveItsSelection() {
        val registry = RecordingRegistry()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val scene = ImageComposeScene(width = 300, height = 200, density = Density(1f))
        try {
            val uiState =
                WindowUiState(
                    name = "main",
                    windowInfo = mutableStateOf(null),
                    style = StyleDefinition(),
                    data = StreamWindowData(stream(scope)),
                )
            WindowFrameTelemetry.setEnabled(true)
            scene.setContent {
                CompositionLocalProvider(LocalSaveableStateRegistry provides registry) {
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
                        surface = { modifier, content ->
                            Box(modifier.drawWithContent { Thread.sleep(25).run { drawContent() } }) { content() }
                        },
                        header = { _, _ -> },
                        listContainer = { _, _, content -> content() },
                        actionContextMenu = { _, _, _ -> },
                        panelContent = { _, _, _, _, _ -> },
                    )
                }
            }
            scene.render()
            assertEquals(
                emptyList(),
                registry.savedSelections(),
                "the window view registered its selection for saving",
            )
            WindowFrameTelemetry.drain { name, _, max, rec, _, _ -> if (name == "main") check(rec >= 1 && max >= 0.0) }
            repeat(3) { scene.render() }
            WindowFrameTelemetry.drain { name, _, _, rec, _, _ -> if (name == "main") assertEquals(0, rec) }
            val timing = WindowFrameTiming("compressed")
            WindowFrameTelemetry.record(timing, 500.0)
            repeat(300) { WindowFrameTelemetry.record(timing, 1.0) }
            WindowFrameTelemetry.drain { _, p95, max, _, _, _ -> assertEquals("1.0/500.0", "$p95/$max") }
        } finally {
            WindowFrameTelemetry.setEnabled(false)
            scene.close()
            scope.cancel()
        }
    }

    @Composable
    private fun TestWindow(
        uiState: WindowUiState,
        surface: @Composable (Modifier, @Composable () -> Unit) -> Unit = { modifier, content -> Box(modifier) { content() } },
        header: @Composable (String, () -> Unit) -> Unit = { _, _ -> },
        listContainer: @Composable (
            LazyListState,
            LazyListMeasuredScrollModel,
            @Composable () -> Unit,
        ) -> Unit = { _, _, content -> Box(Modifier.fillMaxSize()) { content() } },
    ) {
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
            surface = surface,
            header = header,
            listContainer = listContainer,
            actionContextMenu = { _, _, _ -> },
            panelContent = { _, _, _, _, _ -> },
        )
    }

    @OptIn(ExperimentalTestApi::class)
    @Test
    fun `appending a line renders without recomposing the window chrome`() =
        runComposeUiTest {
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            try {
                val stream = stream(scope)
                val uiState = WindowUiState("main", mutableStateOf(null), StyleDefinition(), data = StreamWindowData(stream))
                var tick by mutableIntStateOf(0)
                var surface = 0
                var header = 0
                var container = 0
                var recomposes = 0
                WindowFrameTelemetry.setEnabled(true)
                setContent {
                    TestWindow(
                        uiState = uiState,
                        surface = { modifier, content ->
                            tick
                            surface++
                            Box(modifier) { content() }
                        },
                        header = { _, _ ->
                            tick
                            header++
                            Box(Modifier.height(24.dp))
                        },
                        listContainer = { _, _, content ->
                            tick
                            container++
                            Box(Modifier.fillMaxSize()) { content() }
                        },
                    )
                }
                waitForIdle()
                WindowFrameTelemetry.drain { _, _, _, _, _, _ -> }
                surface = 0
                header = 0
                container = 0
                runBlocking { stream.appendLine(StyledString("appended line")) }
                waitUntil(timeoutMillis = 5_000) {
                    onAllNodesWithText("appended line", useUnmergedTree = true)
                        .fetchSemanticsNodes()
                        .isNotEmpty()
                }
                waitForIdle()
                WindowFrameTelemetry.drain { name, _, _, rec, _, _ -> if (name == "main") recomposes = rec }
                assertEquals(0, recomposes, "appending a line recomposed the window body")
                assertEquals(0, surface, "surface slot recomposed on a line append")
                assertEquals(0, header, "header slot recomposed on a line append")
                assertEquals(0, container, "list container recomposed on a line append")
                // Negative control: state the chrome reads must still recompose it.
                runOnUiThread { tick++ }
                waitForIdle()
                assertTrue(surface > 0 && header > 0 && container > 0, "chrome slots must observe state they read")
            } finally {
                WindowFrameTelemetry.setEnabled(false)
                scope.cancel()
            }
        }

    @OptIn(ExperimentalTestApi::class)
    @Test
    fun `pending follow work resumes on the latest appended line`() =
        runComposeUiTest {
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            try {
                val stream = stream(scope)
                val uiState = WindowUiState("main", mutableStateOf(null), StyleDefinition(), data = StreamWindowData(stream))
                lateinit var scrollState: LazyListState
                mainClock.autoAdvance = false
                setContent {
                    TestWindow(
                        uiState = uiState,
                        listContainer = { state, _, content ->
                            scrollState = state
                            Box(Modifier.fillMaxSize()) { content() }
                        },
                    )
                }
                runBlocking {
                    repeat(80) { stream.appendLine(StyledString("line $it")) }
                    stream.lines.first { it.size == 80 }
                }
                mainClock.autoAdvance = true
                waitUntil(timeoutMillis = 5_000) {
                    onAllNodesWithText("line 79", useUnmergedTree = true)
                        .fetchSemanticsNodes()
                        .isNotEmpty()
                }
                waitForIdle()
                assertFalse(scrollState.canScrollForward, "the viewport should land on the latest line")
            } finally {
                scope.cancel()
            }
        }

    private fun stream(scope: CoroutineScope) =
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
            workQueue = StreamWorkQueue(scope),
            scope = scope,
        )

    /**
     * Records what composition offers to save. A `SelectionState` goes in as the eight-entry list
     * `SelectionState.Saver` makes of it - the selected texts, then the start and end anchors and
     * whether the handles cross - which nothing else the window saves looks like.
     */
    private class RecordingRegistry : SaveableStateRegistry {
        private val providers = mutableMapOf<String, () -> Any?>()

        fun savedSelections(): List<String> =
            providers
                .filter { (_, provider) ->
                    val saved = provider()
                    saved is List<*> && saved.size == 8 && saved[0] is List<*>
                }.keys
                .toList()

        override fun canBeSaved(value: Any): Boolean = true

        override fun consumeRestored(key: String): Any? = null

        override fun performSave(): Map<String, List<Any?>> = emptyMap()

        override fun registerProvider(
            key: String,
            valueProvider: () -> Any?,
        ): SaveableStateRegistry.Entry {
            providers[key] = valueProvider
            return object : SaveableStateRegistry.Entry {
                override fun unregister() {
                    providers.remove(key)
                }
            }
        }
    }
}
