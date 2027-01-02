package warlockfe.warlock3.compose.ui.window

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.v2.runComposeUiTest
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.launch
import warlockfe.warlock3.core.macro.ScrollEvent
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertTrue

/**
 * Seeded chaos stress test and regression coverage for Compose layout/re-entrancy crashes:
 * - #275: BoxWithConstraints sibling next to LazyColumn
 * - #276: scroll macros dispatched during rapid append/trim bursts
 * - #285: closing a sibling pane next to a streaming LazyColumn
 *
 * Configure soak length with `-Dwarlock.stress.steps=<N>` and seed with `-Dwarlock.stress.seed=<S>`.
 */
@OptIn(ExperimentalTestApi::class)
class ComposeLayoutChaosStressTest {
    @Test
    fun seededChaosStressTest() =
        runComposeUiTest {
            val steps = System.getProperty("warlock.stress.steps")?.toIntOrNull() ?: 80
            val seed = System.getProperty("warlock.stress.seed")?.toLongOrNull() ?: 42L
            val rng = Random(seed)

            var lines by mutableStateOf((1L..50L).toList())
            var nextSerial = 51L
            var showSiblingPane by mutableStateOf(true)
            var showBackground by mutableStateOf(true)
            val scrollController = WindowScrollController()

            setContent {
                val scrollState = rememberLazyListState()
                val follower = rememberBottomFollower()
                val scrollScope = rememberCoroutineScope()

                DisposableEffect(scrollController, scrollState, follower) {
                    val handler: (ScrollEvent) -> Unit = { event ->
                        scrollScope.launch {
                            withFrameNanos { }
                            follower.scroll(scrollState, event, "main") { lines.size }
                        }
                    }
                    scrollController.register("main", handler)
                    onDispose { scrollController.unregister("main", handler) }
                }

                FollowTheBottom(
                    follower = follower,
                    scrollState = scrollState,
                    lines = { lines },
                    paused = { false },
                    lineKey = { it },
                )

                Row(Modifier.fillMaxSize()) {
                    Box(Modifier.weight(1f).fillMaxHeight()) {
                        // #275 regression: BoxWithConstraints as sibling, never wrapping LazyColumn
                        if (showBackground) {
                            BoxWithConstraints(Modifier.fillMaxSize()) {
                                BasicText("bg ${maxWidth.value.toInt()}x${maxHeight.value.toInt()}")
                            }
                        }
                        LazyColumn(
                            modifier = Modifier.fillMaxSize(),
                            state = scrollState,
                        ) {
                            items(
                                count = lines.size,
                                key = { index -> lines[index] },
                            ) { index ->
                                BasicText("line ${lines[index]}")
                            }
                        }
                    }
                    // #285 regression: toggling/closing a sibling pane next to a streaming LazyColumn
                    if (showSiblingPane) {
                        Box(Modifier.width(120.dp).fillMaxHeight()) {
                            BasicText("timer pane")
                        }
                    }
                }
            }

            val events = ScrollEvent.entries
            try {
                repeat(steps) {
                    when (rng.nextInt(5)) {
                        0 -> {
                            // Append burst
                            val count = rng.nextInt(1, 15)
                            val appended = (nextSerial until (nextSerial + count)).toList()
                            nextSerial += count
                            lines = lines + appended
                        }

                        1 -> {
                            // Trim burst
                            if (lines.size > 20) {
                                lines = lines.drop(rng.nextInt(1, 10))
                            }
                        }

                        2 -> {
                            // Scroll macro (#276)
                            scrollController.scroll("main", events[rng.nextInt(events.size)])
                        }

                        3 -> {
                            // Toggle sibling pane (#285)
                            showSiblingPane = !showSiblingPane
                        }

                        4 -> {
                            // Toggle background BoxWithConstraints (#275)
                            showBackground = !showBackground
                        }
                    }
                    if (rng.nextBoolean()) {
                        waitForIdle()
                    }
                }
                waitForIdle()
                assertTrue(lines.isNotEmpty(), "Expected lines to remain non-empty (seed=$seed)")
            } catch (t: Throwable) {
                throw AssertionError("ComposeLayoutChaosStressTest failed with seed=$seed, steps=$steps", t)
            }
        }

    @Test
    fun closingSiblingPaneDuringStreamDoesNotCrash() =
        runComposeUiTest {
            var lines by mutableStateOf((1L..30L).toList())
            var showTimer by mutableStateOf(true)

            setContent {
                val scrollState = rememberLazyListState()
                val follower = rememberBottomFollower()
                FollowTheBottom(
                    follower = follower,
                    scrollState = scrollState,
                    lines = { lines },
                    paused = { false },
                    lineKey = { it },
                )
                Row(Modifier.fillMaxSize()) {
                    LazyColumn(modifier = Modifier.weight(1f).fillMaxHeight(), state = scrollState) {
                        items(count = lines.size, key = { lines[it] }) { idx ->
                            BasicText("entry ${lines[idx]}")
                        }
                    }
                    if (showTimer) {
                        Box(Modifier.width(100.dp).fillMaxHeight()) {
                            BasicText("timer")
                        }
                    }
                }
            }

            waitForIdle()
            lines = lines + (31L..60L).toList()
            showTimer = false
            waitForIdle()
            lines = lines + (61L..80L).toList()
            showTimer = true
            waitForIdle()
            assertTrue(lines.size == 80)
        }
}
