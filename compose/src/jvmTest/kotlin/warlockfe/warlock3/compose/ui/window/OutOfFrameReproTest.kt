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
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.asComposeCanvas
import androidx.compose.ui.input.pointer.PointerButtons
import androidx.compose.ui.input.pointer.PointerEventType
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
import warlockfe.warlock3.core.util.SoundPlayer
import warlockfe.warlock3.core.window.WindowInfo
import warlockfe.warlock3.core.window.WindowType
import java.util.concurrent.Callable
import java.util.concurrent.Executors
import kotlin.random.Random
import kotlin.test.Test
import kotlin.time.Duration.Companion.seconds

@OptIn(ExperimentalComposeUiApi::class, InternalComposeUiApi::class)
class OutOfFrameReproTest {
    @Test
    fun fuzzWithOutOfFrameExecutor() =
        withScene(maxLines = 100) { view ->
            view.append(150, waitLines = 100)
            view.frames(5)
            val random = Random(11)
            repeat(600) {
                when (random.nextInt(10)) {
                    0, 1 -> {
                        view.append(1 + random.nextInt(5))
                    }

                    2 -> {
                        view.wheel(if (random.nextBoolean()) -5f else 5f)
                    }

                    3 -> {
                        view.pointer(PointerEventType.Press, Offset(20f + random.nextInt(240), random.nextInt(180).toFloat()))
                        view.pointer(PointerEventType.Move, Offset(20f + random.nextInt(240), random.nextInt(180).toFloat()))
                        view.pointer(PointerEventType.Release, Offset(20f + random.nextInt(240), random.nextInt(180).toFloat()))
                    }

                    4 -> {
                        view.click(Offset(264f, 172f))
                    }

                    5 -> {
                        runBlocking { view.stream.clear() }
                    }

                    6 -> {
                        view.pointer(PointerEventType.Press, Offset(20f, 30f))
                    }

                    7 -> {
                        view.pointer(PointerEventType.Release, Offset(20f, 30f))
                    }

                    8 -> {
                        view.pointer(PointerEventType.Move, Offset(20f, 60f + random.nextInt(80).toFloat()))
                    }

                    9 -> {
                        view.frames(2)
                    }
                }
                view.frames(1)
                view.failures.forEach { throw it }
            }
        }

    @Test
    fun pinnedSelectionWithOutOfFrameExecutor() =
        withScene(maxLines = 100) { view ->
            view.append(100, waitLines = 100)
            view.frames(3)
            repeat(40) {
                view.wheel(5f)
                view.frames(1)
            }
            view.pointer(PointerEventType.Press, Offset(20f, 20f))
            view.pointer(PointerEventType.Move, Offset(20f, 60f))
            view.frames(2)
            repeat(60) {
                view.wheel(-5f)
                view.frames(1)
            }
            repeat(60) {
                view.append(1)
                view.frames(2)
                view.failures.forEach { throw it }
            }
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
        val scope: CoroutineScope,
    ) {
        val failures = mutableListOf<Throwable>()

        fun frames(count: Int) = repeat(count) { frame() }

        fun pointer(
            type: PointerEventType,
            position: Offset,
        ) = call {
            runCatching {
                sendPointer(type, position)
            }.onFailure { failures += it }
        }

        var sendPointer: (PointerEventType, Offset) -> Unit = { _, _ -> }

        fun click(position: Offset) {
            pointer(PointerEventType.Move, position)
            pointer(PointerEventType.Press, position)
            frames(1)
            pointer(PointerEventType.Release, position)
        }

        fun wheel(delta: Float) {
            call {
                runCatching {
                    sendWheel(delta)
                }.onFailure { failures += it }
            }
        }

        var sendWheel: (Float) -> Unit = {}

        fun append(
            count: Int,
            waitLines: Int? = null,
        ) {
            runBlocking {
                repeat(count) { stream.appendLine(StyledString("line"), ignoreWhenBlank = false, showWhenClosed = null) }
                if (waitLines != null) {
                    withTimeout(20.seconds) { stream.lines.first { it.size >= waitLines } }
                }
            }
        }
    }

    private fun withScene(
        maxLines: Int,
        block: (View) -> Unit,
    ) {
        val threadExec = Executors.newSingleThreadExecutor()

        fun <T> call(action: () -> T): T = threadExec.submit(Callable(action)).get()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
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
                            followsNewText = true,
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
        val surface = Surface.makeRasterN32Premul(300, 200)
        val canvas = surface.canvas.asComposeCanvas()
        var frameTime = 0L
        val dispatcher = threadExec.asCoroutineDispatcher()
        call {
            androidx.compose.ui.platform
                .registerSkikoComposeImplementation()
        }
        val recomposer = call { FrameRecomposer(dispatcher, {}) }
        val scene: ComposeScene =
            call {
                CanvasLayersComposeScene(
                    recomposer,
                    Density(1f),
                    LayoutDirection.Ltr,
                    IntSize(300, 200),
                    context,
                    {},
                    {},
                )
            }
        val failures = mutableListOf<Throwable>()
        try {
            val view =
                View(stream, { action -> call(action) }, {
                    call {
                        try {
                            frameTime += 16_000_000
                            executor.drain()
                            recomposer.performFrame(frameTime)
                            Snapshot.sendApplyNotifications()
                            scene.measureAndLayout()
                            Snapshot.sendApplyNotifications()
                            scene.measureAndLayout()
                            scene.draw(canvas)
                        } catch (t: Throwable) {
                            failures += t
                            throw t
                        }
                    }
                }, scope)
            view.sendPointer = { type, pos ->
                scene.sendPointerEvent(
                    type,
                    pos,
                    timeMillis = frameTime / 1_000_000,
                    buttons = if (type == PointerEventType.Release) PointerButtons() else PointerButtons(isPrimaryPressed = true),
                )
            }
            view.sendWheel = { delta ->
                scene.sendPointerEvent(
                    PointerEventType.Scroll,
                    Offset(100f, 100f),
                    scrollDelta = Offset(0f, delta),
                    timeMillis = frameTime / 1_000_000,
                )
            }
            call {
                scene.setContent {
                    val entry = remember { FocusRequester() }
                    Box(Modifier.fillMaxSize()) {
                        Box(Modifier.size(1.dp).focusRequester(entry).focusable())
                        LaunchedEffect(Unit) { entry.requestFocus() }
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
                            listContainer = { _, heightModel, content ->
                                DesktopStreamListContainer(heightModel, content = content)
                            },
                            actionContextMenu = { _, _, _ -> },
                            panelContent = { _, _, _, _, _ -> },
                        )
                    }
                }
            }
            view.frames(3)
            block(view)
            failures.forEach { throw it }
        } finally {
            call { scene.close() }
            call { recomposer.close() }
            surface.close()
            scope.cancel()
            threadExec.shutdown()
        }
    }
}
