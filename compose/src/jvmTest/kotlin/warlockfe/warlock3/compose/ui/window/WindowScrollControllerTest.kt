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
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import warlockfe.warlock3.core.macro.ScrollEvent
import java.util.concurrent.Callable
import java.util.concurrent.Executors
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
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
        withList(lineCount = 0) { _, scroll, _ ->
            ScrollEvent.entries.forEach { scroll(it) }
        }

    @Test
    fun bufferBottomAndTopReachTheEnds() =
        withList(lineCount = 100) { state, scroll, _ ->
            scroll(ScrollEvent.BUFFER_BOTTOM)
            assertFalse(state.canScrollForward, "at the bottom")
            scroll(ScrollEvent.BUFFER_TOP)
            assertEquals(0, state.firstVisibleItemIndex)
            assertFalse(state.canScrollBackward, "at the top")
        }

    @Test
    fun pageScrollsRecordProfilingSamples() {
        InteractionProfiling.enabled = true
        val samples = mutableListOf<InteractionSample>()
        InteractionProfiling.onInteraction = { samples += it }
        try {
            withList(lineCount = 100) { _, scroll, _ ->
                scroll(ScrollEvent.LINE_UP)
                assertTrue(samples.isEmpty(), "only page scrolls are instrumented")
                scroll(ScrollEvent.PAGE_UP)
                scroll(ScrollEvent.PAGE_DOWN)
            }
            assertEquals(listOf("story_page_scroll", "story_page_scroll"), samples.map { it.name })
            assertTrue(samples.all { it.durationMs >= 0.0 })
            assertEquals(listOf(100, 100), samples.map { it.itemCount })
            assertTrue(samples.all { it.runId == InteractionProfiling.currentSession().runId })
        } finally {
            InteractionProfiling.enabled = false
            InteractionProfiling.onInteraction = null
        }
    }

    // A page scroll suspends on the list's scroll mutex; a Stop or restart while it waits must not
    // let the scroll report into the run that replaced it.
    @Test
    fun aPageScrollHeldAcrossStopAndRestartIsDropped() =
        withList(lineCount = 100) { state, sendScroll, runOnList ->
            InteractionProfiling.enabled = true
            val samples = mutableListOf<InteractionSample>()
            InteractionProfiling.onInteraction = { samples += it }
            try {
                runOnList {
                    val stoppedRun = InteractionProfiling.currentSession().runId
                    val holding = CompletableDeferred<Unit>()
                    val release = CompletableDeferred<Unit>()
                    val holder =
                        launch {
                            state.scroll {
                                holding.complete(Unit)
                                release.await()
                            }
                        }
                    holding.await()
                    val pageScroll = launch(start = CoroutineStart.UNDISPATCHED) { state.applyScrollEvent(ScrollEvent.PAGE_UP) }
                    assertFalse(pageScroll.isCompleted, "the page scroll finished before Stop/Start")
                    InteractionProfiling.enabled = false
                    InteractionProfiling.enabled = true
                    assertNotEquals(stoppedRun, InteractionProfiling.currentSession().runId, "the restart reused the stopped run")
                    release.complete(Unit)
                    holder.join()
                    pageScroll.join()
                }
                assertTrue(samples.isEmpty(), "a page scroll from the stopped run was reported to the new run")
                sendScroll(ScrollEvent.PAGE_DOWN)
                val fresh = samples.single()
                assertEquals("story_page_scroll", fresh.name)
                assertTrue(fresh.durationMs >= 0.0)
                assertEquals(100, fresh.itemCount)
                assertEquals(InteractionProfiling.currentSession().runId, fresh.runId)
            } finally {
                InteractionProfiling.enabled = false
                InteractionProfiling.onInteraction = null
            }
        }

    private fun withList(
        lineCount: Int,
        block: (state: LazyListState, scroll: (ScrollEvent) -> Unit, runOnList: (suspend CoroutineScope.() -> Unit) -> Unit) -> Unit,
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
                block(
                    state,
                    { event ->
                        call {
                            runBlocking { state.applyScrollEvent(event) }
                            scene.render()
                        }
                    },
                ) { actions ->
                    call {
                        runBlocking { actions() }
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
