package warlockfe.warlock3.compose.ui.window

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.InternalComposeTracingApi
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.LocalSaveableStateRegistry
import androidx.compose.runtime.saveable.SaveableStateRegistry
import androidx.compose.runtime.tooling.RecompositionTracer
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.click
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.performMouseInput
import androidx.compose.ui.test.v2.runComposeUiTest
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.seanproctor.docking.model.WindowId
import com.seanproctor.docking.ui.DockArea
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withContext
import org.jetbrains.jewel.foundation.theme.JewelTheme
import org.jetbrains.jewel.intui.standalone.theme.IntUiTheme
import org.jetbrains.jewel.intui.standalone.theme.default
import org.jetbrains.jewel.intui.standalone.theme.lightThemeDefinition
import org.jetbrains.jewel.ui.ComponentStyling
import warlockfe.warlock3.compose.GameConnection
import warlockfe.warlock3.compose.deleteTestDir
import warlockfe.warlock3.compose.desktop.ui.game.DesktopGameView
import warlockfe.warlock3.compose.model.GameScreen
import warlockfe.warlock3.compose.model.GameState
import warlockfe.warlock3.compose.testAppContainer
import warlockfe.warlock3.compose.ui.game.FakeWarlockClient
import warlockfe.warlock3.compose.util.HighlightIndex
import warlockfe.warlock3.core.text.StyleDefinition
import warlockfe.warlock3.core.text.StyledString
import warlockfe.warlock3.core.util.SoundPlayer
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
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

    @OptIn(ExperimentalTestApi::class, InternalComposeTracingApi::class, ExperimentalCoroutinesApi::class)
    @Test
    fun `appending renders without recomposing docked main chrome or desktop scrollbar`() =
        runComposeUiTest {
            val dir = Files.createTempDirectory("main-recompose-test")
            Dispatchers.setMain(Dispatchers.Unconfined)
            val probe = RecompositionProbe("WarlockDockingRenderer.kt", "DesktopGameDocking.kt", "GameDocking.kt", "WindowView.jvm.kt")
            val tracing = RecompositionTracer(probe).installTracing(Dispatchers.Unconfined)
            val container = runBlocking { testAppContainer(dir, Dispatchers.IO) }
            val registry = container.windowRegistryFactory.create()
            val client = FakeWarlockClient(registry)
            val gameState = GameState()
            runBlocking { container.gameViewModelFactory.start(GameConnection(client, registry, "key", null), gameState) }
            val viewModel = assertIs<GameScreen.ConnectedGameState>(gameState.screen).viewModel
            try {
                WindowFrameTelemetry.setEnabled(true)
                setContent {
                    IntUiTheme(theme = JewelTheme.lightThemeDefinition(), styling = ComponentStyling.default()) {
                        DesktopGameView(
                            viewModel,
                            sideBarVisible = false,
                            Modifier.size(360.dp, 240.dp),
                        ) { state, mod -> DockArea(state, WindowId.MAIN, mod) }
                    }
                }
                waitForIdle()
                assertTrue(probe.initialReads > 0, "probe should observe docked main chrome and scrollbar reads")
                WindowFrameTelemetry.drain { _, _, _, _, _, _ -> }
                probe.reset()
                val stream = client.getStream("main") as ComposeTextStream
                runBlocking { stream.appendLine(StyledString("appended line")) }
                waitUntil(timeoutMillis = 5_000) { hasText("appended line") }
                waitForIdle()
                var recomposes = 0
                WindowFrameTelemetry.drain { name, _, _, rec, _, _ -> if (name == "main") recomposes = rec }
                assertEquals(0, recomposes, "appending a line recomposed the main window body")
                assertEquals(0, probe.chromeRecompositions, "appending a line recomposed the docked main chrome")
                runBlocking {
                    repeat(80) { stream.appendLine(StyledString("line $it")) }
                    stream.lines.first { it.size == 81 }
                }
                waitUntil(timeoutMillis = 5_000) { hasText("line 79") }
                waitForIdle()
                probe.reset()
                runBlocking {
                    stream.appendLine(StyledString("another line"))
                    stream.lines.first { it.size == 82 }
                }
                waitUntil(timeoutMillis = 5_000) { hasText("another line") }
                waitForIdle()
                assertEquals(0, probe.scrollbarRecompositions, "appending to a scrollable list recomposed the desktop scrollbar")
                assertEquals(0, probe.chromeRecompositions, "appending to a scrollable list recomposed the docked chrome")
                val listNode = onNode(SemanticsMatcher.keyIsDefined(SemanticsProperties.CollectionInfo))
                val bounds = listNode.fetchSemanticsNode().boundsInRoot

                fun scrollRange() = listNode.fetchSemanticsNode().config[SemanticsProperties.VerticalScrollAxisRange]
                val maxScroll = scrollRange().maxValue()
                listNode.performMouseInput { click(Offset(bounds.width - with(density) { 12.dp.toPx() }, 10f)) }
                waitForIdle()
                assertEquals(maxScroll, scrollRange().value(), "clicking in the last 8dp of text rows must not scroll")
                listNode.performMouseInput {
                    moveTo(Offset(bounds.width - with(density) { 4.dp.toPx() }, 10f))
                    press()
                }
                mainClock.advanceTimeBy(50)
                waitForIdle()
                val afterFirstPage = scrollRange().value()
                assertTrue(
                    afterFirstPage in 1f..(maxScroll - 1f),
                    "initial track press should page up one screen: $afterFirstPage/$maxScroll",
                )
                mainClock.advanceTimeBy(1_200)
                listNode.performMouseInput { release() }
                waitForIdle()
                assertTrue(scrollRange().value() < afterFirstPage / 2f, "holding track should page repeatedly")
                runBlocking {
                    stream.clear()
                    stream.lines.first { it.isEmpty() }
                }
                waitUntil(timeoutMillis = 5_000) { !hasText("line 0") }
                assertTrue(probe.scrollbarRecompositions > 0, "clearing must recompose the scrollbar when scrollability flips")
                probe.reset()
                viewModel.selectWindow("thoughts")
                waitForIdle()
                assertTrue(probe.chromeRecompositions > 0, "docked chrome must recompose when selection changes")
            } finally {
                WindowFrameTelemetry.setEnabled(false)
                tracing.cancel()
                runBlocking { viewModel.close() }
                container.externalScope.coroutineContext[Job]?.cancel()
                Dispatchers.resetMain()
                deleteTestDir(dir)
            }
        }

    @OptIn(ExperimentalTestApi::class)
    @Test
    fun `pending follow resumes on latest line and newer line cancels superseded follow`() =
        runComposeUiTest {
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            try {
                val stream = stream(scope)
                val uiState = WindowUiState("main", mutableStateOf(null), StyleDefinition(), data = StreamWindowData(stream))
                val findState = MutableStateFlow<WindowFindUiState?>(null)
                val findController =
                    object : WindowFindController {
                        override val state = findState
                        override val focused = MutableStateFlow(false)

                        override fun setQuery(query: String) {}

                        override fun next() {}

                        override fun previous() {}

                        override fun close() {}

                        override fun setFocused(focused: Boolean) {}
                    }
                lateinit var scrollState: LazyListState
                mainClock.autoAdvance = false
                setContent {
                    CompositionLocalProvider(LocalWindowFindController provides findController) {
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
                            surface = { m, c -> Box(m) { c() } },
                            header = { _, _ -> },
                            listContainer = { s, _, c ->
                                scrollState = s
                                Box(Modifier.fillMaxSize()) { c() }
                            },
                            actionContextMenu = { _, _, _ -> },
                            panelContent = { _, _, _, _, _ -> },
                        )
                    }
                }
                runBlocking {
                    repeat(80) { stream.appendLine(StyledString("line $it")) }
                    stream.lines.first { it.size == 80 }
                }
                mainClock.autoAdvance = true
                waitUntil(timeoutMillis = 5_000) {
                    !scrollState.canScrollForward && scrollState.firstVisibleItemIndex > 0 &&
                        hasText("line 79")
                }
                waitForIdle()
                val bottomIndex = scrollState.firstVisibleItemIndex
                val held = CompletableDeferred<Unit>()
                val release = CompletableDeferred<Unit>()
                var blockerJob: Job? = null
                val blocker =
                    scope.launch {
                        scrollState.scroll {
                            blockerJob = currentCoroutineContext()[Job]
                            held.complete(Unit)
                            withContext(NonCancellable) { release.await() }
                        }
                    }
                try {
                    runBlocking { held.await() }
                    runBlocking {
                        stream.appendLine(StyledString("pending follow"))
                        stream.lines.first { it.size == 81 }
                    }
                    waitForIdle()
                    waitUntil(timeoutMillis = 5_000) { blockerJob?.isCancelled == true }
                    findState.value = WindowFindUiState("main", "", 0, 0, emptyMap(), null, null)
                    waitUntil(timeoutMillis = 5_000) { hasText("Find in window") }
                    waitForIdle()
                    runBlocking {
                        stream.appendLine(StyledString("suppressed line"))
                        stream.lines.first { it.size == 82 }
                    }
                    waitForIdle()
                    release.complete(Unit)
                    runBlocking { blocker.join() }
                    waitForIdle()
                    assertEquals(bottomIndex, scrollState.firstVisibleItemIndex, "suppressed follow moved viewport")
                } finally {
                    release.complete(Unit)
                }
            } finally {
                scope.cancel()
            }
        }

    @OptIn(ExperimentalTestApi::class)
    private fun ComposeUiTest.hasText(text: String) = onAllNodesWithText(text, useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty()

    @OptIn(InternalComposeTracingApi::class)
    private class RecompositionProbe(
        private vararg val files: String,
    ) : RecompositionTracer.TraceCollector {
        var initialReads = 0
        var chromeRecompositions = 0
        var scrollbarRecompositions = 0

        fun reset() {
            chromeRecompositions = 0
            scrollbarRecompositions = 0
        }

        override fun beginSection(
            sectionName: String,
            flowIds: List<Long>,
        ) {}

        override fun endSection() {}

        override fun instantEvent(
            sectionName: String,
            stackTrace: List<StackTraceElement>,
            id: Int,
            flowIds: List<Long>,
        ) {
            val scaffoldIdx = stackTrace.indexOfFirst { it.fileName == "WindowViewScaffold.kt" }
            val jvmIdx = stackTrace.indexOfFirst { it.fileName == "WindowView.jvm.kt" }
            val inJvm = jvmIdx >= 0 && (scaffoldIdx < 0 || jvmIdx < scaffoldIdx)
            val isRecompose = stackTrace.any { it.fileName == "RecomposeScopeImpl.kt" }
            if (inJvm) {
                initialReads++
                if (isRecompose) scrollbarRecompositions++
            }
            if (isRecompose &&
                (inJvm || stackTrace.any { it.fileName in files && it.fileName != "WindowView.jvm.kt" })
            ) {
                chromeRecompositions++
            }
        }

        override fun isEnabled() = true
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
