package warlockfe.warlock3.compose.ui.window

import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.snapshots.Snapshot
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class InteractionProfilingTest {
    @AfterTest
    fun reset() {
        InteractionProfiling.enabled = false
        InteractionProfiling.onInteraction = null
    }

    @Test
    fun disabledIsNoOpAndInFlightAcrossStopIsDropped() =
        runBlocking {
            val samples = mutableListOf<InteractionSample>()
            InteractionProfiling.onInteraction = { samples += it }
            assertEquals(7, InteractionProfiling.measure("story_page_scroll", 3) { 7 })
            assertTrue(samples.isEmpty())
            InteractionProfiling.enabled = true
            InteractionProfiling.measure("story_page_scroll", 42) {}
            assertEquals(InteractionSample("story_page_scroll", samples.single().durationMs, 42), samples.single())
            assertTrue(samples.single().durationMs >= 0.0)
            InteractionProfiling.onInteraction = null
            assertEquals(9, InteractionProfiling.measure("story_page_scroll", 5) { 9 })
            assertEquals(1, samples.size)
            samples.clear()
            InteractionProfiling.onInteraction = { samples += it }
            val entered = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            val held =
                launch {
                    InteractionProfiling.measure("story_page_scroll", 5) {
                        entered.complete(Unit)
                        release.await()
                    }
                }
            entered.await()
            InteractionProfiling.enabled = false
            InteractionProfiling.enabled = true
            release.complete(Unit)
            held.join()
            assertTrue(samples.isEmpty())
            InteractionProfiling.measure("story_page_scroll", 5) {}
            assertEquals(1, samples.size)
        }

    @Test
    fun prefixSumRebuildRecordsFirstReadCacheHitAndInvalidation() {
        InteractionProfiling.enabled = true
        val samples = mutableListOf<InteractionSample>()
        InteractionProfiling.onInteraction = { samples += it }
        val heights = mutableStateMapOf(0L to 20, 1L to 30)
        val model = LazyListMeasuredScrollModel(LazyListState(), { 3 }, { it.toLong() }, { true }, heights)
        assertEquals(75.0, model.contentSize)
        assertEquals(listOf("prefix_sum_rebuild" to 3), samples.map { it.name to it.itemCount })
        assertTrue(samples.single().durationMs >= 0.0)
        assertEquals(75.0, model.contentSize)
        assertEquals(1, samples.size)
        heights[0L] = 50
        Snapshot.sendApplyNotifications()
        assertEquals(120.0, model.contentSize)
        assertEquals(2, samples.size)
        assertEquals("prefix_sum_rebuild" to 3, samples.last().let { it.name to it.itemCount })
        model.recordHeight(2L, 25)
        Snapshot.sendApplyNotifications()
        assertEquals(105.0, model.contentSize)
        assertEquals(2, samples.size, "an incremental height update must not emit a rebuild sample")
    }
}
