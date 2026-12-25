package warlockfe.warlock3.compose.ui.window

import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.text.BasicText
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.runBlocking
import warlockfe.warlock3.compose.ui.game.MAIN_WINDOW_NAME
import warlockfe.warlock3.core.macro.ScrollEvent
import java.util.concurrent.Callable
import java.util.concurrent.Executors
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class WindowScrollControllerTest {
    @Test
    fun aScrollReachesOnlyARegisteredWindow() {
        val controller = WindowScrollController()
        val received = mutableListOf<ScrollEvent>()
        controller.register("main") { received += it }

        assertTrue(controller.scroll("main", ScrollEvent.PAGE_UP))
        assertFalse(controller.scroll("thoughts", ScrollEvent.PAGE_DOWN), "an unregistered window takes nothing")
        assertEquals(listOf(ScrollEvent.PAGE_UP), received)
    }

    // The phone runs every tab through one call site, so a window can be registered again before
    // the composition that registered it first is disposed.
    @Test
    fun aStaleUnregisterLeavesTheNewerHandlerInPlace() {
        val controller = WindowScrollController()
        val old: (ScrollEvent) -> Unit = {}
        var newer = 0
        val current: (ScrollEvent) -> Unit = { newer++ }
        controller.register("main", old)
        controller.register("main", current)

        controller.unregister("main", old)

        assertTrue(controller.scroll("main", ScrollEvent.BUFFER_BOTTOM))
        assertEquals(1, newer)
    }

    @Test
    fun anUnregisteredWindowIsGone() {
        val controller = WindowScrollController()
        val handler: (ScrollEvent) -> Unit = {}
        controller.register("main", handler)
        controller.unregister("main", handler)

        assertFalse(controller.scroll("main", ScrollEvent.BUFFER_BOTTOM))
    }

    // A window just cleared, or one the game has not written to yet: BUFFER_BOTTOM used to call
    // scrollToItem(-1), which throws.
    @Test
    fun everyScrollIsSafeOnAnEmptyWindow() =
        withList(lineCount = 0) { _, scroll ->
            ScrollEvent.entries.forEach { scroll(it, MAIN_WINDOW_NAME) }
        }

    @Test
    fun bufferBottomAndTopReachTheEnds() =
        withList(lineCount = 100) { state, scroll ->
            scroll(ScrollEvent.BUFFER_BOTTOM, MAIN_WINDOW_NAME)
            assertFalse(state.canScrollForward, "at the bottom")
            scroll(ScrollEvent.BUFFER_TOP, MAIN_WINDOW_NAME)
            assertEquals(0, state.firstVisibleItemIndex)
            assertFalse(state.canScrollBackward, "at the top")
        }

    @Test
    fun pageScrollsRecordOnlyStoryWindow() =
        withList(lineCount = 100) { _, scroll ->
            InteractionProfiling.enabled = true
            val samples = mutableListOf<InteractionSample>()
            InteractionProfiling.onInteraction = { samples += it }
            try {
                scroll(ScrollEvent.LINE_UP, MAIN_WINDOW_NAME)
                scroll(ScrollEvent.PAGE_UP, "thoughts")
                scroll(ScrollEvent.PAGE_DOWN, "thoughts")
                assertTrue(samples.isEmpty(), "only Story page scrolls are instrumented")
                scroll(ScrollEvent.PAGE_UP, MAIN_WINDOW_NAME)
                scroll(ScrollEvent.PAGE_DOWN, MAIN_WINDOW_NAME)
                assertEquals(listOf("story_page_scroll", "story_page_scroll"), samples.map { it.name })
                assertTrue(samples.all { it.durationMs >= 0.0 && it.itemCount == 100 })
            } finally {
                InteractionProfiling.enabled = false
                InteractionProfiling.onInteraction = null
            }
        }

    private fun withList(
        lineCount: Int,
        block: (state: LazyListState, scroll: (ScrollEvent, String) -> Unit) -> Unit,
    ) {
        val thread = Executors.newSingleThreadExecutor()

        fun <T> call(action: () -> T): T = thread.submit(Callable(action)).get()
        try {
            val state = LazyListState()
            val scene = call { ImageComposeScene(300, 200, Density(1f), coroutineContext = thread.asCoroutineDispatcher()) }
            try {
                call {
                    scene.setContent {
                        LazyColumn(state = state) {
                            items(lineCount) { BasicText("line $it", Modifier.fillMaxWidth().height(20.dp)) }
                        }
                    }
                    scene.render()
                }
                block(state) { event, windowName ->
                    call {
                        runBlocking { state.applyScrollEvent(event, windowName) }
                        scene.render()
                    }
                }
            } finally {
                call { scene.close() }
            }
        } finally {
            thread.shutdown()
        }
    }
}
