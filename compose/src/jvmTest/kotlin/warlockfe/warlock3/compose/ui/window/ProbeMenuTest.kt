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
class ProbeMenuTest {
    @Test
    fun popupDuringLayout() {
        val threadExec = Executors.newSingleThreadExecutor()

        fun <T> call(action: () -> T): T = threadExec.submit(Callable(action)).get()
        val failures = mutableListOf<Throwable>()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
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

                fun drain() {
                    while (queue.isNotEmpty()) queue.removeLast().invoke()
                }
            }
        val context =
            object : PlatformContext by PlatformContext.Empty() {
                override val outOfFrameExecutor: PlatformOutOfFrameExecutor
                    get() = executor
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
                    IntSize(320, 240),
                    context,
                    {},
                    {},
                )
            }
        try {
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
                            surface = { modifier, c -> Box(modifier) { c() } },
                            header = { _, _ -> },
                            listContainer = { _, _, c -> c() },
                            actionContextMenu = { _, _, _ -> },
                            panelContent = { _, _, _, _, _ -> },
                        )
                    }
                }
            }
            fun frame() =
                call {
                    try {
                        frameTime += 16_000_000
                        executor.drain()
                        recomposer.performFrame(frameTime)
                        androidx.compose.runtime.snapshots.Snapshot.sendApplyNotifications()
                        scene.measureAndLayout()
                        androidx.compose.runtime.snapshots.Snapshot.sendApplyNotifications()
                        scene.measureAndLayout()
                        scene.draw(canvas)
                    } catch (t: Throwable) {
                        failures += t
                    }
                }
            runBlocking {
                repeat(100) { stream.appendLine(StyledString("line $it"), ignoreWhenBlank = false, showWhenClosed = null) }
                withTimeout(10.seconds) { stream.lines.first { it.size >= 100 } }
            }
            repeat(3) { frame() }
            repeat(80) { round ->
                call {
                    try {
                        val p = Offset(15f + (round % 4) * 10f, 20f + (round % 8) * 12f)
                        scene.sendPointerEvent(
                            PointerEventType.Press, p, timeMillis = frameTime / 1_000_000,
                            buttons = PointerButtons(isSecondaryPressed = true),
                            button = androidx.compose.ui.input.pointer.PointerButton.Secondary,
                        )
                        scene.sendPointerEvent(
                            PointerEventType.Release, p, timeMillis = frameTime / 1_000_000,
                            buttons = PointerButtons(),
                            button = androidx.compose.ui.input.pointer.PointerButton.Secondary,
                        )
                    } catch (t: Throwable) { failures += t }
                }
                frame()
                call {
                    try {
                        scene.size = IntSize(if (round % 2 == 0) 340 else 320, if (round % 2 == 0) 260 else 240)
                    } catch (t: Throwable) { failures += t }
                }
                runBlocking {
                    stream.appendLine(StyledString("extra $round"), ignoreWhenBlank = false, showWhenClosed = null)
                }
                frame()
            }
            println("MENUFAILS " + failures.map { it.toString() })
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
