package warlockfe.warlock3.compose.ui.window

import androidx.compose.foundation.layout.size
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.InternalComposeUiApi
import androidx.compose.ui.Modifier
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
import com.seanproctor.docking.model.WindowId
import com.seanproctor.docking.ui.DockArea
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.jetbrains.jewel.foundation.theme.JewelTheme
import org.jetbrains.jewel.intui.standalone.theme.IntUiTheme
import org.jetbrains.jewel.intui.standalone.theme.default
import org.jetbrains.jewel.intui.standalone.theme.lightThemeDefinition
import org.jetbrains.jewel.ui.ComponentStyling
import org.jetbrains.skia.Surface
import warlockfe.warlock3.compose.GameConnection
import warlockfe.warlock3.compose.desktop.ui.game.DesktopGameView
import warlockfe.warlock3.compose.model.GameScreen
import warlockfe.warlock3.compose.model.GameState
import warlockfe.warlock3.compose.testAppContainer
import warlockfe.warlock3.compose.ui.game.FakeWarlockClient
import warlockfe.warlock3.core.text.StyledString
import java.nio.file.Files
import java.util.concurrent.Callable
import java.util.concurrent.Executors
import kotlin.test.Test
import kotlin.test.assertIs
import kotlin.time.Duration.Companion.seconds

@OptIn(ExperimentalComposeUiApi::class, InternalComposeUiApi::class)
class ProbeDockTest {
    @Test
    fun dockSceneStress() {
        val dir = Files.createTempDirectory("probe-dock")
        val threadExec = Executors.newSingleThreadExecutor()

        fun <T> call(action: () -> T): T = threadExec.submit(Callable(action)).get()
        val container = runBlocking { testAppContainer(dir, Dispatchers.IO) }
        val registry = container.windowRegistryFactory.create()
        val client = FakeWarlockClient(registry)
        val gameState = GameState()
        runBlocking { container.gameViewModelFactory.start(GameConnection(client, registry, "key", null), gameState) }
        val viewModel = assertIs<GameScreen.ConnectedGameState>(gameState.screen).viewModel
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
        val surface = Surface.makeRasterN32Premul(900, 700)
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
                    IntSize(900, 700),
                    context,
                    {},
                    {},
                )
            }
        try {
            call {
                scene.setContent {
                    IntUiTheme(theme = JewelTheme.lightThemeDefinition(), styling = ComponentStyling.default()) {
                        DesktopGameView(
                            viewModel,
                            sideBarVisible = false,
                            Modifier.size(900.dp, 700.dp),
                        ) { state, mod -> DockArea(state, WindowId.MAIN, mod) }
                    }
                }
            }
            fun frame() =
                call {
                    frameTime += 16_000_000
                    executor.drain()
                    recomposer.performFrame(frameTime)
                    androidx.compose.runtime.snapshots.Snapshot.sendApplyNotifications()
                    scene.measureAndLayout()
                    androidx.compose.runtime.snapshots.Snapshot.sendApplyNotifications()
                    scene.measureAndLayout()
                    scene.draw(canvas)
                }
            val mainStream = runBlocking { client.getStream("main") as ComposeTextStream }
            runBlocking {
                mainStream.setMaxLines(2600)
                repeat(3000) { mainStream.appendLine(StyledString("line $it")) }
                withTimeout(20.seconds) { mainStream.lines.first { it.size >= 2500 } }
            }
            repeat(3) { frame() }
            repeat(300) { round ->
                runBlocking {
                    repeat(2) { n -> mainStream.appendLine(StyledString("extra $round $n")) }
                }
                if (round == 100) {
                    runBlocking { mainStream.setMaxLines(1800) }
                }
                if (round == 200) {
                    runBlocking { mainStream.setMaxLines(3200) }
                }
                if (round == 150) {
                    call {
                        scene.sendPointerEvent(
                            PointerEventType.Press,
                            Offset(200f, 200f),
                            timeMillis = frameTime / 1_000_000,
                            buttons = PointerButtons(isPrimaryPressed = true),
                        )
                    }
                }
                if (round in 151..250 && round % 5 == 0) {
                    call {
                        scene.sendPointerEvent(
                            PointerEventType.Move,
                            Offset(200f, 200f + (round - 150) * 3f),
                            timeMillis = frameTime / 1_000_000,
                            buttons = PointerButtons(isPrimaryPressed = true),
                        )
                    }
                }
                if (round % 9 == 0) {
                    call {
                        if (round % 18 == 0) viewModel.openWindow("thoughts") else viewModel.closeWindow("thoughts")
                    }
                }
                if (round % 11 == 0) {
                    call { viewModel.selectWindow("main") }
                }
                if (round % 3 == 0) {
                    call {
                        pointerPressDrag(
                            scene,
                            frameTime,
                            x = 100f + (round % 5) * 20f,
                            y = 60f + (round % 12) * 20f,
                        )
                    }
                }
                call {
                    scene.sendPointerEvent(
                        PointerEventType.Scroll,
                        Offset(200f, 200f),
                        scrollDelta = Offset(0f, if (round % 2 == 0) -4f else 4f),
                        timeMillis = frameTime / 1_000_000,
                    )
                }
                frame()
                if (round % 7 == 0) {
                    call {
                        scene.size = IntSize(if (round % 14 == 0) 820 else 900, if (round % 14 == 0) 640 else 700)
                    }
                }
            }
        } finally {
            runBlocking { viewModel.close() }
            container.externalScope.coroutineContext[Job]?.cancel()
            call { scene.close() }
            call { recomposer.close() }
            surface.close()
            threadExec.shutdown()
            dir.toFile().deleteRecursively()
        }
    }

    private fun pointerPressDrag(
        scene: ComposeScene,
        frameTime: Long,
        x: Float,
        y: Float,
    ) {
        scene.sendPointerEvent(
            PointerEventType.Press,
            Offset(x, y),
            timeMillis = frameTime / 1_000_000,
            buttons = PointerButtons(isPrimaryPressed = true),
        )
        scene.sendPointerEvent(
            PointerEventType.Move,
            Offset(x, y + 40f),
            timeMillis = frameTime / 1_000_000,
            buttons = PointerButtons(isPrimaryPressed = true),
        )
        scene.sendPointerEvent(
            PointerEventType.Release,
            Offset(x, y + 40f),
            timeMillis = frameTime / 1_000_000,
            buttons = PointerButtons(),
        )
    }
}
