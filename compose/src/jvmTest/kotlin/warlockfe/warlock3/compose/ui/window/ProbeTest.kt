package warlockfe.warlock3.compose.ui.window

import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.movableContentOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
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
import androidx.compose.ui.platform.PlatformPrefetchRequest
import androidx.compose.ui.platform.PlatformPrefetchRequestScope
import androidx.compose.ui.platform.PlatformPrefetchScheduler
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
import kotlin.test.Test
import kotlin.time.Duration.Companion.seconds

@OptIn(ExperimentalComposeUiApi::class, InternalComposeUiApi::class)
class ProbeTest {
    @Test
    fun movableContentMoveWhileSelecting() {
        val threadExec = Executors.newSingleThreadExecutor()

        fun <T> call(action: () -> T): T = threadExec.submit(Callable(action)).get()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val stream =
            ComposeTextStream(
                id = "main",
                maxLines = 2500,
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
        val executor =
            object : PlatformOutOfFrameExecutor {
                private val queue = ArrayDeque<() -> Unit>()

                override fun schedule(block: () -> Unit) {
                    queue.addLast(block)
                }

                override fun drainScheduledWorkForTest() = drain()

                var scheduledHigh = 0
                var scheduledLow = 0
                var executed = 0

                fun drain() {
                    while (queue.isNotEmpty()) queue.removeLast().invoke()
                }
            }
        val prefetch =
            object : PlatformPrefetchScheduler {
                private val high = ArrayDeque<PlatformPrefetchRequest>()
                private val low = ArrayDeque<PlatformPrefetchRequest>()

                override fun scheduleHighPriorityPrefetch(request: PlatformPrefetchRequest) {
                    scheduledHigh++
                    high.addLast(request)
                }

                override fun scheduleLowPriorityPrefetch(request: PlatformPrefetchRequest) {
                    scheduledLow++
                    low.addLast(request)
                }

                var scheduledHigh = 0
                var scheduledLow = 0
                var executed = 0

                fun drain() {
                    val scope =
                        object : PlatformPrefetchRequestScope {
                            override fun availableTimeNanos(): Long = 1L
                        }
                    val m = PlatformPrefetchRequest::class.java.methods.first { it.name == "execute" }
                    var budget = 1
                    while (high.isNotEmpty() && budget-- > 0) { executed++; m.invoke(high.removeFirst(), scope) }
                    while (low.isNotEmpty() && budget-- > 0) { executed++; m.invoke(low.removeFirst(), scope) }
                }
            }
        val context =
            object : PlatformContext by PlatformContext.Empty() {
                override val outOfFrameExecutor: PlatformOutOfFrameExecutor
                    get() = executor

                override val prefetchScheduler: PlatformPrefetchScheduler
                    get() = prefetch
            }
        val surface = Surface.makeRasterN32Premul(420, 360)
        val canvas = surface.canvas.asComposeCanvas()
        var frameTime = 0L
        val dispatcher = threadExec.asCoroutineDispatcher()
        call { androidx.compose.ui.platform.registerSkikoComposeImplementation() }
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
        val placed = mutableStateOf(true)
        try {
            call {
                scene.setContent {
                    val entry = remember { FocusRequester() }
                    val content =
                        remember {
                            movableContentOf {
                                Box(Modifier.fillMaxSize()) {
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
                                        surface = { modifier, c -> Box(modifier) { c() } },
                                        header = { _, _ -> },
                                        listContainer = { _, _, c -> c() },
                                        actionContextMenu = { _, _, _ -> },
                                        panelContent = { _, _, _, _, _ -> },
                                    )
                                }
                            }
                        }
                    Box(Modifier.fillMaxSize()) {
                        Box(Modifier.size(1.dp).focusRequester(entry).focusable())
                        LaunchedEffect(Unit) { entry.requestFocus() }
                        if (placed.value) {
                            Box(Modifier.fillMaxSize()) { content() }
                        } else {
                            Box(Modifier.fillMaxSize()) { content() }
                        }
                    }
                }
            }
            fun frame() =
                call {
                    frameTime += 16_000_000
                    executor.drain()
                    prefetch.drain()
                    recomposer.performFrame(frameTime)
                    recomposer.performFrame(frameTime)
                    androidx.compose.runtime.snapshots.Snapshot.sendApplyNotifications()
                    scene.measureAndLayout()
                    scene.measureAndLayout()
                    scene.draw(canvas)
                }
            fun append(count: Int) =
                runBlocking {
                    repeat(count) { stream.appendLine(StyledString("line"), ignoreWhenBlank = false, showWhenClosed = null) }
                }
            fun lines(count: Int) =
                runBlocking {
                    withTimeout(10.seconds) { stream.lines.first { it.size >= count } }
                }
            fun pointer(
                type: PointerEventType,
                pos: Offset,
            ) = call {
                scene.sendPointerEvent(
                    type,
                    pos,
                    timeMillis = frameTime / 1_000_000,
                    buttons = if (type == PointerEventType.Release) PointerButtons() else PointerButtons(isPrimaryPressed = true),
                )
            }
            runBlocking { append(3000); lines(2500) }
            repeat(3) { frame() }
            repeat(500) { step ->
                if (step % 7 == 0) {
                    runBlocking { append(3) }
                }
                if (step % 11 == 0) {
                    call {
                        scene.sendPointerEvent(
                            PointerEventType.Scroll,
                            Offset(100f, 100f),
                            scrollDelta = Offset(0f, if ((step / 11) % 2 == 0) -60f else 60f),
                            timeMillis = frameTime / 1_000_000,
                        )
                    }
                }
                if (step == 20) {
                    pointer(PointerEventType.Press, Offset(20f, 30f))
                    pointer(PointerEventType.Move, Offset(20f, 150f))
                }
                if (step == 300) {
                    runBlocking { stream.setMaxLines(1800) }
                }
                if (step == 400) {
                    runBlocking { stream.setMaxLines(3200) }
                }
                frame()
            }
            println("PREFETCH high=${prefetch.scheduledHigh} low=${prefetch.scheduledLow} executed=${prefetch.executed}")
        } finally {
            call { scene.close() }
            call { recomposer.close() }
            surface.close()
            scope.cancel()
            threadExec.shutdown()
        }
    }
}
