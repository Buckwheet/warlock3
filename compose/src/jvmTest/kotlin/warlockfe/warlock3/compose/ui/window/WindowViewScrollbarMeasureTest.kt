package warlockfe.warlock3.compose.ui.window

import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.InternalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.asComposeCanvas
import androidx.compose.ui.platform.FrameRecomposer
import androidx.compose.ui.platform.PlatformContext
import androidx.compose.ui.platform.PlatformOutOfFrameExecutor
import androidx.compose.ui.scene.CanvasLayersComposeScene
import androidx.compose.ui.scene.ComposeScene
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.jetbrains.skia.Surface
import warlockfe.warlock3.compose.util.HighlightIndex
import warlockfe.warlock3.core.text.StyleDefinition
import warlockfe.warlock3.core.text.StyledString
import warlockfe.warlock3.core.text.WarlockColor
import warlockfe.warlock3.core.util.SoundPlayer
import warlockfe.warlock3.core.window.BackgroundFlash
import warlockfe.warlock3.core.window.WindowInfo
import warlockfe.warlock3.core.window.WindowType
import java.util.concurrent.Callable
import java.util.concurrent.Executors
import kotlin.test.Test
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

/**
 * Regression test for the stream's scrollbar/list feedback loop.
 *
 * The desktop scrollbar reads the lazy list's height model (`heightModel.contentSize >
 * heightModel.viewportSize`) during composition, while the height model is written from inside the
 * LazyColumn's measure/layout pass (`recordRowHeight`). The frame ordering mirrors the desktop
 * scene (frame recomposition, then a measure pass, snapshot notification, and a second measure
 * pass), which is the ordering in which an invalidated subcomposition around the list - the old
 * `BoxWithConstraints` wrapper - used to recompose while the LazyColumn was measuring, detaching
 * item nodes that the measure pass still measured and throwing
 * `IllegalStateException: LayoutNode should be attached to an owner`.
 */
@OptIn(ExperimentalComposeUiApi::class, InternalComposeUiApi::class)
class WindowViewScrollbarMeasureTest {
    @Test
    fun scrollbarStateChangeDuringMeasureDoesNotDetachListRows() =
        withScene { view ->
            view.append(20)
            view.frames(3)
            repeat(10) { step ->
                view.append(4)
                view.frames(2)
            }
            val model = view.model ?: error("the scrollbar container never composed")
            assertTrue(model.contentSize > 0.0, "rows were laid out and recorded their heights")
            assertTrue(
                model.contentSize > model.viewportSize,
                "the stream's canScroll state flipped from false to true while measuring rows",
            )
        }

    private class ManualExecutor : PlatformOutOfFrameExecutor {
        private val queue = ArrayDeque<() -> Unit>()

        override fun schedule(block: () -> Unit) {
            queue.addLast(block)
        }

        override fun drainScheduledWorkForTest() {
            drain()
        }

        fun drain() {
            while (queue.isNotEmpty()) {
                queue.removeLast().invoke()
            }
        }
    }

    private class View(
        val stream: ComposeTextStream,
        private val call: (() -> Unit) -> Unit,
        private val frame: () -> Unit,
    ) {
        var model: LazyListMeasuredScrollModel? = null
        var openWindows by mutableStateOf(listOf("main"))

        fun frames(count: Int) = repeat(count) { frame() }

        fun append(count: Int) {
            runBlocking {
                repeat(count) { stream.appendLine(StyledString("line"), ignoreWhenBlank = false, showWhenClosed = null) }
                withTimeout(20.seconds) { stream.lines.first { it.size >= count } }
            }
        }
    }

    private fun withScene(block: (View) -> Unit) {
        val threadExec = Executors.newSingleThreadExecutor()
        var scope: CoroutineScope? = null
        var recomposer: FrameRecomposer? = null
        var scene: ComposeScene? = null
        var surface: Surface? = null

        fun <T> call(action: () -> T): T = threadExec.submit(Callable(action)).get()

        try {
            scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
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
                    workQueue = StreamWorkQueue(scope),
                    scope = scope,
                )
            val uiState =
                WindowUiState(
                    name = "main",
                    windowInfo =
                        mutableStateOf(
                            WindowInfo(
                                name = "main",
                                title = "main",
                                subtitle = null,
                                windowType = WindowType.STREAM,
                                showTimestamps = false,
                                backgroundImage = null,
                                followsNewText = false,
                            ),
                        ),
                    style = StyleDefinition(),
                    data = StreamWindowData(stream),
                )
            val executor = ManualExecutor()
            val context =
                object : PlatformContext by PlatformContext.Empty() {
                    override val outOfFrameExecutor: PlatformOutOfFrameExecutor
                        get() = executor
                }
            surface = Surface.makeRasterN32Premul(300, 200)
            val canvas = surface.canvas.asComposeCanvas()
            var frameTime = 0L
            val dispatcher = threadExec.asCoroutineDispatcher()
            call {
                androidx.compose.ui.platform
                    .registerSkikoComposeImplementation()
            }
            val frameRecomposer = call { FrameRecomposer(dispatcher, {}) }
            recomposer = frameRecomposer
            val composeScene =
                call {
                    CanvasLayersComposeScene(
                        frameRecomposer,
                        Density(1f),
                        LayoutDirection.Ltr,
                        IntSize(300, 200),
                        context,
                        {},
                        {},
                    )
                }
            scene = composeScene
            val view =
                View(
                    stream,
                    { action -> call(action) },
                    {
                        call {
                            frameTime += 16_000_000
                            executor.drain()
                            println("PHASE performFrame")
                            frameRecomposer.performFrame(frameTime)
                            println("PHASE sendApply1")
                            Snapshot.sendApplyNotifications()
                            println("PHASE measure1")
                            composeScene.measureAndLayout()
                            composeScene.size = IntSize(if ((frameTime / 16_000_000) % 2 == 0L) 320 else 300, 200)
                            println("PHASE sendApply2")
                            Snapshot.sendApplyNotifications()
                            executor.drain()
                            println("PHASE measure2")
                            composeScene.measureAndLayout()
                            executor.drain()
                            println("PHASE draw")
                            composeScene.draw(canvas)
                            executor.drain()
                            println("PHASE end")
                        }
                    },
                )
            call {
                composeScene.setContent {
                    val entry = remember { FocusRequester() }
                    Box(Modifier.fillMaxSize()) {
                        Box(Modifier.size(1.dp).focusRequester(entry).focusable())
                        LaunchedEffect(Unit) { entry.requestFocus() }
                        WindowViewScaffold(
                            uiState = uiState,
                            canHide = false,
                            defaultStyle = StyleDefinition(),
                            isSelected = true,
                            openWindows = view.openWindows,
                            menuData = null,
                            onActionClick = { null },
                            onCloseClick = {},
                            onSelect = {},
                            onOpenWindowSettings = {},
                            clearStream = {},
                            defaultFontSize = 14.sp,
                            surface = { modifier, content -> Box(modifier) { content() } },
                            header = { _, _ -> },
                            listContainer = { _, heightModel, content ->
                                view.model = heightModel
                                DesktopStreamListContainer(heightModel, content = content)
                            },
                            actionContextMenu = { _, _, _ -> },
                            panelContent = { _, _, _, _, _ -> },
                        )
                    }
                }
            }
            view.frames(1)
            block(view)
        } finally {
            runCatching { scene?.let { composeScene -> call { composeScene.close() } } }
            runCatching { recomposer?.let { frameRecomposer -> call { frameRecomposer.close() } } }
            runCatching { surface?.close() }
            runCatching { scope?.cancel() }
            threadExec.shutdown()
        }
    }
}
