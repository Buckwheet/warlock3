package warlockfe.warlock3.compose.ui.window

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.InternalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asComposeCanvas
import androidx.compose.ui.layout.SubcomposeLayout
import androidx.compose.ui.layout.SubcomposeLayoutState
import androidx.compose.ui.layout.SubcomposeSlotReusePolicy
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.FrameRecomposer
import androidx.compose.ui.platform.PlatformContext
import androidx.compose.ui.platform.PlatformOutOfFrameExecutor
import androidx.compose.ui.scene.CanvasLayersComposeScene
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.LayoutDirection
import kotlinx.coroutines.asCoroutineDispatcher
import org.jetbrains.skia.Surface
import java.util.concurrent.Callable
import java.util.concurrent.Executors
import kotlin.random.Random
import kotlin.test.Test

@OptIn(ExperimentalComposeUiApi::class, InternalComposeUiApi::class)
class SynthReproTest {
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

    @Composable
    private fun OldBody(
        rows: List<Long>,
        heights: MutableMap<Long, Int>,
        state: LazyListState,
        follow: Boolean,
    ) {
        BoxWithConstraints(Modifier.fillMaxSize()) {
            val canScroll by remember { derivedStateOf { heights.isNotEmpty() } }
            Box(Modifier.fillMaxSize()) {
                if (canScroll) {
                    BasicText("")
                }
                LazyColumn(state = state, modifier = Modifier.fillMaxSize()) {
                    items(count = rows.size, key = { rows[it] }) { index ->
                        val serial = rows[index]
                        Box(
                            Modifier
                                .fillMaxWidth()
                                .onSizeChanged { heights[serial] = it.height },
                        ) {
                            BasicText("line $serial")
                        }
                    }
                }
            }
        }
        if (follow) {
            LaunchedEffect(rows.size) {
                state.scrollToItem(rows.lastIndex)
            }
        }
    }

    @Test
    fun fuzz() {
        val threadExec = Executors.newSingleThreadExecutor()

        fun <T> call(action: () -> T): T = threadExec.submit(Callable(action)).get()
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
        call { androidx.compose.ui.platform.registerSkikoComposeImplementation() }
        val recomposer = call { FrameRecomposer(dispatcher, {}) }
        val scene =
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
        val rows = mutableStateOf(List(20) { it.toLong() })
        val heights = mutableStateMapOf<Long, Int>()
        val state = LazyListState()
        val slot = mutableStateOf(0)
        val follow = mutableStateOf(true)
        val subState = SubcomposeLayoutState(SubcomposeSlotReusePolicy(10))
        try {
            call {
                scene.setContent {
                    SubcomposeLayout(subState, Modifier.fillMaxSize()) { constraints ->
                        val measurables =
                            subcompose(slot.value) {
                                OldBody(rows.value, heights, state, follow.value)
                            }
                        val placeables = measurables.map { it.measure(constraints) }
                        layout(constraints.maxWidth, constraints.maxHeight) {
                            placeables.forEach { it.place(0, 0) }
                        }
                    }
                }
            }
            val random = Random(249)
            var nextSerial = 20L
            var seed = 0
            fun frame(
                drainBefore: Boolean = true,
                drainMid: Boolean = false,
                drainAfter: Boolean = false,
                between: () -> Unit = {},
            ) {
                call {
                    frameTime += 16_000_000
                    if (drainBefore) executor.drain()
                    recomposer.performFrame(frameTime)
                    Snapshot.sendApplyNotifications()
                    scene.measureAndLayout()
                    if (drainMid) executor.drain()
                    between()
                    Snapshot.sendApplyNotifications()
                    scene.measureAndLayout()
                    if (drainAfter) executor.drain()
                    scene.draw(canvas)
                }
            }
            frame()
            repeat(3) { frame() }
            repeat(300) { step ->
                seed = random.nextInt(1000)
                if (random.nextInt(3) == 0) {
                    val count = 1 + random.nextInt(5)
                    rows.value = rows.value.drop(random.nextInt(minOf(3, rows.value.size))) + List(count) { nextSerial++ }
                }
                val action = random.nextInt(8)
                when (action) {
                    0 -> {
                        slot.value = 1 - slot.value
                    }

                    1 -> {
                        repeat(2) { frame { scene.size = IntSize(if (random.nextBoolean()) 320 else 300, 200) } }
                    }

                    2 -> {
                        follow.value = !follow.value
                    }

                    3 -> {
                        frame(
                            drainBefore = random.nextBoolean(),
                            drainMid = random.nextBoolean(),
                            drainAfter = random.nextBoolean(),
                        )
                    }

                    4 -> {
                        rows.value = rows.value.reversed()
                    }

                    5 -> {
                        rows.value = List(10 + random.nextInt(30)) { it.toLong() + (nextSerial - 20L) }
                        nextSerial += 50
                    }
                }
                frame(
                    drainBefore = random.nextBoolean(),
                    drainMid = random.nextBoolean(),
                    drainAfter = random.nextBoolean(),
                    between = { if (random.nextInt(4) == 0) scene.size = IntSize(if (random.nextBoolean()) 320 else 300, 200) },
                )
                if (step % 50 == 0) {
                    println("STEP $step seed=$seed")
                }
            }
        } finally {
            call { scene.close() }
            call { recomposer.close() }
            surface.close()
            threadExec.shutdown()
        }
    }
}
