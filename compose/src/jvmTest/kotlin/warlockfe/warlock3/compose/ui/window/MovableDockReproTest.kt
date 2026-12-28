package warlockfe.warlock3.compose.ui.window

import androidx.compose.foundation.layout.size
import androidx.compose.runtime.CompositionLocalProvider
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
import com.seanproctor.docking.model.DockRegion
import com.seanproctor.docking.model.DockableId
import com.seanproctor.docking.model.WindowId
import com.seanproctor.docking.state.DockState
import com.seanproctor.docking.state.DockTarget
import com.seanproctor.docking.ui.DockArea
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.asCoroutineDispatcher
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
import warlockfe.warlock3.compose.model.GameScreen
import warlockfe.warlock3.compose.model.GameState
import warlockfe.warlock3.compose.testAppContainer
import warlockfe.warlock3.compose.ui.game.DockedWindow
import warlockfe.warlock3.compose.ui.game.FakeWarlockClient
import warlockfe.warlock3.compose.ui.game.rememberGameDockState
import warlockfe.warlock3.core.text.StyledString
import warlockfe.warlock3.core.text.WarlockColor
import warlockfe.warlock3.core.window.BackgroundFlash
import java.nio.file.Files
import java.util.concurrent.Callable
import java.util.concurrent.Executors
import kotlin.math.abs
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertIs
import kotlin.time.Duration.Companion.seconds

@OptIn(ExperimentalComposeUiApi::class, InternalComposeUiApi::class)
class MovableDockReproTest {
    private class ManualExecutor : PlatformOutOfFrameExecutor {
        private val queue = ArrayDeque<() -> Unit>()

        override fun schedule(block: () -> Unit) {
            queue.addLast(block)
        }

        override fun drainScheduledWorkForTest() = drain()

        fun drain() {
            while (queue.isNotEmpty()) queue.removeLast().invoke()
        }
    }

    @Test
    fun fuzzDockedStream() {
        val dir = Files.createTempDirectory("movable-dock-test")
        val threadExec = Executors.newSingleThreadExecutor()

        fun <T> call(action: () -> T): T = threadExec.submit(Callable(action)).get()
        val container = runBlocking { testAppContainer(dir, Dispatchers.IO) }
        val registry = container.windowRegistryFactory.create()
        val client = FakeWarlockClient(registry)
        val gameState = GameState()
        runBlocking {
            container.gameViewModelFactory.start(GameConnection(client, registry, "key", null), gameState)
            client.characterId.value = "Tester"
            container.windowSettingRepository.openWindow("Tester", "thoughts")
        }
        val viewModel = assertIs<GameScreen.ConnectedGameState>(gameState.screen).viewModel
        val executor = ManualExecutor()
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
        var dockState: DockState? = null
        val flashState = androidx.compose.runtime.mutableStateOf(emptyMap<String, BackgroundFlash>())
        var flashSerial = 0L
        try {
            call {
                scene.setContent {
                    IntUiTheme(theme = JewelTheme.lightThemeDefinition(), styling = ComponentStyling.default()) {
                        CompositionLocalProvider(LocalBackgroundFlashes provides flashState.value) {
                            val state =
                                rememberGameDockState(
                                    viewModel = viewModel,
                                    trailingActions = { _, _ -> },
                                    windowContent = { window ->
                                        DockedWindow(viewModel, window)
                                    },
                                )
                            dockState = state
                            DockArea(state, WindowId.MAIN, Modifier.size(900.dp, 700.dp))
                        }
                    }
                }
            }
            fun frame() {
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
            }
            fun pointer(
                type: PointerEventType,
                pos: Offset,
                buttons: PointerButtons = if (type == PointerEventType.Release) PointerButtons() else PointerButtons(isPrimaryPressed = true),
            ) = call {
                scene.sendPointerEvent(type, pos, timeMillis = frameTime / 1_000_000, buttons = buttons)
            }
            val mainStream = runBlocking { client.getStream("main") as ComposeTextStream }
            runBlocking {
                repeat(120) { mainStream.appendLine(StyledString("line $it")) }
                withTimeout(20.seconds) { mainStream.lines.first { it.size >= 120 } }
            }
            repeat(5) { frame() }
            val random = Random(249)
            repeat(400) { step ->
                when (random.nextInt(14)) {
                    0, 1 -> runBlocking {
                        repeat(1 + random.nextInt(4)) { mainStream.appendLine(StyledString("extra $step $it")) }
                    }

                    2 -> call {
                        scene.sendPointerEvent(
                            PointerEventType.Scroll,
                            Offset(200f, 200f),
                            scrollDelta = Offset(0f, if (random.nextBoolean()) -5f else 5f),
                            timeMillis = frameTime / 1_000_000,
                        )
                    }

                    3 -> {
                        val x = 60f + random.nextInt(300)
                        val y = 60f + random.nextInt(250)
                        pointer(PointerEventType.Press, Offset(x, y))
                        pointer(PointerEventType.Move, Offset(x, y + 30f))
                        frame()
                        pointer(PointerEventType.Release, Offset(x, y + 30f))
                    }

                    4 -> {
                        pointer(PointerEventType.Move, Offset(600f, 40f))
                        pointer(PointerEventType.Press, Offset(600f, 40f))
                        pointer(PointerEventType.Move, Offset(600f, 140f))
                        pointer(PointerEventType.Release, Offset(600f, 140f))
                    }

                    5 -> call { viewModel.openWindow("thoughts") }

                    6 -> call { viewModel.closeWindow("thoughts") }

                    7 -> call { viewModel.selectWindow("main") }

                    8 -> {
                        val region = listOf(DockRegion.Center, DockRegion.East, DockRegion.South)[random.nextInt(3)]
                        call {
                            runCatching {
                                dockState!!.dock(
                                    DockableId(if (random.nextBoolean()) "main" else "thoughts"),
                                    DockTarget.OnDockable(DockableId(if (random.nextBoolean()) "main" else "thoughts")),
                                    region,
                                    0.5f,
                                )
                            }
                        }
                    }

                    9 -> call {
                        scene.size = IntSize(if (random.nextBoolean()) 820 else 900, if (random.nextBoolean()) 640 else 700)
                    }

                    10 -> call {
                        flashSerial++
                        flashState.value =
                            mapOf(
                                "main" to
                                    BackgroundFlash(
                                        color = WarlockColor("#FF0000"),
                                        total = 10.seconds,
                                        fadeIn = 2.seconds,
                                        fadeOut = 1.seconds,
                                        serial = flashSerial,
                                    ),
                            )
                    }

                    11 -> {
                        pointer(PointerEventType.Move, Offset(264f, 172f))
                        pointer(PointerEventType.Press, Offset(264f, 172f))
                        pointer(PointerEventType.Release, Offset(264f, 172f))
                    }

                    12 -> call { executor.drain() }

                    13 -> repeat(2) { frame() }
                }
                frame()
            }
        } finally {
            call { scene.close() }
            call { recomposer.close() }
            surface.close()
            runBlocking { viewModel.close() }
            container.externalScope.coroutineContext[Job]?.cancel()
            threadExec.shutdown()
            dir.toFile().deleteRecursively()
        }
    }
}
