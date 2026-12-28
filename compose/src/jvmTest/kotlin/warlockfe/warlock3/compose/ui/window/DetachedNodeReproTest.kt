package warlockfe.warlock3.compose.ui.window

import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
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
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.pointer.PointerButtons
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.unit.Density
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

@OptIn(ExperimentalComposeUiApi::class)
class DetachedNodeReproTest {
    @Test
    fun fuzzScrollbackTrimWhileSelectionPinned() =
        withView(maxLines = 100) { view ->
            view.append(150, waitLines = 100)
            view.frames(3)
            view.pointer(PointerEventType.Press, Offset(20f, 30f))
            view.pointer(PointerEventType.Move, Offset(20f, 60f))
            view.frames(2)
            repeat(200) { step ->
                view.append(5)
                view.frames(1)
                if (step % 10 == 0) {
                    view.wheel(-5f)
                    view.frames(2)
                }
                view.failures.forEach { throw it }
            }
        }

    @Test
    fun fuzzRandomOperations() =
        withView(maxLines = 120) { view ->
            view.append(150, waitLines = 120)
            view.frames(5)
            val random = Random(249)
            repeat(500) {
                when (random.nextInt(9)) {
                    0, 1 -> view.append(1 + random.nextInt(5))
                    2 -> view.wheel(if (random.nextBoolean()) -5f else 5f)
                    3 -> {
                        view.pointer(PointerEventType.Press, Offset(20f + random.nextInt(240), random.nextInt(180).toFloat()))
                        view.pointer(PointerEventType.Move, Offset(20f + random.nextInt(240), random.nextInt(180).toFloat()))
                        view.pointer(PointerEventType.Release, Offset(20f + random.nextInt(240), random.nextInt(180).toFloat()))
                    }

                    4 -> view.click(Offset(264f, 172f))
                    5 -> runBlocking { view.stream.clear() }
                    6 -> view.pointer(PointerEventType.Press, Offset(20f, 30f))
                    7 -> view.pointer(PointerEventType.Release, Offset(20f, 30f))
                    8 -> view.pointer(PointerEventType.Move, Offset(20f, 60f + random.nextInt(80).toFloat()))
                }
                view.frames(1)
                view.failures.forEach { throw it }
            }
        }

    @Test
    fun fuzzLargeBufferRekey() =
        withView(maxLines = 3000) { view ->
            view.append(2400, waitLines = 2400)
            view.frames(5)
            val random = Random(42)
            repeat(300) {
                when (random.nextInt(6)) {
                    0, 1, 2 -> view.append(1 + random.nextInt(20))
                    3 -> view.wheel(if (random.nextBoolean()) -5f else 5f)
                    4 -> {
                        view.pointer(PointerEventType.Press, Offset(20f, 30f))
                        view.pointer(PointerEventType.Move, Offset(20f, 80f))
                        view.pointer(PointerEventType.Release, Offset(20f, 80f))
                    }

                    5 -> runBlocking { view.stream.clear() }
                }
                view.frames(1)
                view.failures.forEach { throw it }
            }
        }

    @Test
    fun pinnedRowsFarFromViewportWhenBufferTrims() =
        withView(maxLines = 100) { view ->
            view.append(100, waitLines = 100)
            view.frames(3)
            // Scroll up to the oldest rows.
            repeat(40) {
                view.wheel(5f)
                view.frames(1)
            }
            view.pointer(PointerEventType.Press, Offset(20f, 20f))
            view.pointer(PointerEventType.Move, Offset(20f, 60f))
            view.pointer(PointerEventType.Release, Offset(20f, 60f))
            view.frames(2)
            // Scroll down to the newest rows, leaving the selection's rows pinned off-screen.
            repeat(60) {
                view.wheel(-5f)
                view.frames(1)
            }
            // Append lines one at a time so the buffer trims under the pinned rows.
            repeat(40) {
                view.append(1)
                view.frames(2)
                view.failures.forEach { throw it }
            }
        }

    @Test
    fun pinnedRowsFarFromViewportThenClearedAndRefilled() =
        withView(maxLines = 100) { view ->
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
            runBlocking { view.stream.clear() }
            view.frames(2)
            view.append(100, waitLines = 100)
            view.frames(3)
            view.failures.forEach { throw it }
        }

    @Test
    fun rekeyModulusShrinkWithPinnedSelection() =
        withView(maxLines = 2200) { view ->
            view.appendUntilSerial(5000, lastSerial = 4999)
            view.frames(5)
            // Select near the bottom, then scroll up so pinned rows sit far from the viewport.
            view.pointer(PointerEventType.Press, Offset(20f, 150f))
            view.pointer(PointerEventType.Move, Offset(20f, 180f))
            view.frames(2)
            repeat(10) {
                view.wheel(5f)
                view.frames(1)
            }
            runBlocking { view.stream.setMaxLines(2000) }
            view.frames(5)
            view.failures.forEach { throw it }
            repeat(20) {
                view.append(1)
                view.frames(1)
                view.failures.forEach { throw it }
            }
        }

    @Test
    fun rekeyModulusGrowWithPinnedSelection() =
        withView(maxLines = 2047) { view ->
            view.appendUntilSerial(5000, lastSerial = 4999)
            view.frames(5)
            view.pointer(PointerEventType.Press, Offset(20f, 150f))
            view.pointer(PointerEventType.Move, Offset(20f, 180f))
            view.frames(2)
            repeat(10) {
                view.wheel(5f)
                view.frames(1)
            }
            runBlocking { view.stream.setMaxLines(2048) }
            view.frames(3)
            view.append(1)
            view.frames(5)
            view.failures.forEach { throw it }
            repeat(20) {
                view.append(1)
                view.frames(1)
                view.failures.forEach { throw it }
            }
        }

    @Test
    fun movingWindowBetweenParentsWhileStreaming() =
        withView(maxLines = 200, movableHost = true) { view ->
            view.append(150, waitLines = 150)
            view.frames(3)
            val random = Random(7)
            repeat(200) {
                when (random.nextInt(5)) {
                    0, 1 -> view.append(1 + random.nextInt(10))
                    2 -> view.toggleHost()
                    3 -> {
                        view.pointer(PointerEventType.Press, Offset(20f, 30f))
                        view.pointer(PointerEventType.Move, Offset(20f, 80f))
                        view.pointer(PointerEventType.Release, Offset(20f, 80f))
                    }

                    4 -> view.wheel(if (random.nextBoolean()) -5f else 5f)
                }
                view.frames(1)
                view.failures.forEach { throw it }
            }
        }

    @Composable
    private fun TestWindow(
        uiState: WindowUiState,
        view: View,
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
            defaultFontSize = 14.sp,
            surface = { modifier, content -> Box(modifier) { content() } },
            header = { _, _ -> },
            listContainer = { _, _, content ->
                view.listContainerRecompositions++
                content()
            },
            actionContextMenu = { _, _, _ -> },
            panelContent = { _, _, _, _, _ -> },
        )
    }

    private class View(
        val stream: ComposeTextStream,
        private val scene: ImageComposeScene,
        private val call: (() -> Unit) -> Unit,
        val scope: CoroutineScope,
        val toggleHost: () -> Unit = {},
    ) {
        val failures = mutableListOf<Throwable>()
        var frameTime = 0L
        var listContainerRecompositions = 0

        fun frames(count: Int) =
            repeat(count) {
                frameTime += 16_000_000
                call {
                    runCatching { scene.render(frameTime) }.onFailure { failures += it }
                }
            }

        fun pointer(
            type: PointerEventType,
            position: Offset,
        ) = call {
            runCatching {
                scene.sendPointerEvent(
                    type,
                    position,
                    timeMillis = frameTime / 1_000_000,
                    buttons = if (type == PointerEventType.Release) PointerButtons() else PointerButtons(isPrimaryPressed = true),
                )
            }.onFailure { failures += it }
        }

        fun click(position: Offset) {
            pointer(PointerEventType.Move, position)
            pointer(PointerEventType.Press, position)
            frames(1)
            pointer(PointerEventType.Release, position)
        }

        fun wheel(delta: Float) {
            call {
                runCatching {
                    scene.sendPointerEvent(
                        PointerEventType.Scroll,
                        Offset(100f, 100f),
                        scrollDelta = Offset(0f, delta),
                        timeMillis = frameTime / 1_000_000,
                    )
                }.onFailure { failures += it }
            }
        }

        fun append(count: Int, waitLines: Int? = null) {
            runBlocking {
                repeat(count) { stream.appendLine(StyledString("line"), ignoreWhenBlank = false, showWhenClosed = null) }
                if (waitLines != null) {
                    withTimeout(20.seconds) { stream.lines.first { it.size >= waitLines } }
                }
            }
        }

        fun appendUntilSerial(count: Int, lastSerial: Long) {
            runBlocking {
                repeat(count) { stream.appendLine(StyledString("line"), ignoreWhenBlank = false, showWhenClosed = null) }
                withTimeout(60.seconds) { stream.lines.first { it.lastOrNull()?.serialNumber == lastSerial } }
            }
        }
    }

    private fun withView(
        movableHost: Boolean = false,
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
        val scene = call { ImageComposeScene(300, 200, Density(1f), coroutineContext = threadExec.asCoroutineDispatcher()) }
        try {
            val hostLeft = mutableStateOf(true)
            val view =
                View(
                    stream,
                    scene,
                    { action -> call(action) },
                    scope,
                    toggleHost = { call { hostLeft.value = !hostLeft.value } },
                )
            call {
                scene.setContent {
                    val entry = remember { FocusRequester() }
                    Box(Modifier.fillMaxSize()) {
                        Box(Modifier.size(1.dp).focusRequester(entry).focusable())
                        LaunchedEffect(Unit) { entry.requestFocus() }
                        if (movableHost) {
                            val movable =
                                remember {
                                    movableContentOf<WindowUiState> { state ->
                                        TestWindow(state, view)
                                    }
                                }
                            if (hostLeft.value) {
                                Box(Modifier.fillMaxSize()) { movable(uiState) }
                            } else {
                                Column(Modifier.fillMaxSize()) {
                                    Box(Modifier.size(1.dp))
                                    Box(Modifier.fillMaxSize()) { movable(uiState) }
                                }
                            }
                        } else {
                            TestWindow(uiState, view)
                        }
                    }
                }
            }
            view.frames(2)
            block(view)
        } finally {
            call { scene.close() }
            scope.cancel()
            threadExec.shutdown()
        }
    }
}
