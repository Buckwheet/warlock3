package warlockfe.warlock3.compose.ui.window

import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.runtime.mutableStateMapOf
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

class InteractionProfilingTest {
    @AfterTest
    fun reset() {
        InteractionProfiling.enabled = false
        InteractionProfiling.onInteraction = null
    }

    @Test
    fun disabledIsNoOpAndEnabledRecordsNameDurationAndItemCount() {
        val samples = mutableListOf<InteractionSample>()
        InteractionProfiling.onInteraction = { samples += it }
        assertEquals(7, InteractionProfiling.measure("story_page_scroll", itemCount = 3) { 7 })
        assertTrue(samples.isEmpty())
        InteractionProfiling.enabled = true
        InteractionProfiling.measure("story_page_scroll", itemCount = 42) {}
        val sample = samples.single()
        assertEquals("story_page_scroll", sample.name)
        assertTrue(sample.durationMs >= 0.0)
        assertEquals(42, sample.itemCount)
        assertEquals(InteractionProfiling.currentSession().runId, sample.runId)
    }

    @Test
    fun aMeasurementHeldAcrossStopAndRestartIsDropped() =
        runBlocking {
            InteractionProfiling.enabled = true
            val samples = mutableListOf<InteractionSample>()
            InteractionProfiling.onInteraction = { samples += it }
            val entered = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            val held =
                launch {
                    InteractionProfiling.measure("story_page_scroll", itemCount = 5) {
                        entered.complete(Unit)
                        release.await()
                    }
                }
            entered.await()
            val stoppedRun = InteractionProfiling.currentSession().runId
            InteractionProfiling.enabled = false
            InteractionProfiling.enabled = true
            assertNotEquals(stoppedRun, InteractionProfiling.currentSession().runId, "the restart reused the stopped run")
            release.complete(Unit)
            held.join()
            assertTrue(samples.isEmpty(), "a measurement from the stopped run was reported to the new run")

            InteractionProfiling.measure("story_page_scroll", itemCount = 5) {}
            val fresh = samples.single()
            assertEquals(InteractionProfiling.currentSession().runId, fresh.runId)
        }

    @Test
    fun aMeasurementHeldAcrossStopIsDropped() =
        runBlocking {
            InteractionProfiling.enabled = true
            val samples = mutableListOf<InteractionSample>()
            InteractionProfiling.onInteraction = { samples += it }
            val entered = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            val held =
                launch {
                    InteractionProfiling.measure("story_page_scroll", itemCount = 5) {
                        entered.complete(Unit)
                        release.await()
                    }
                }
            entered.await()
            InteractionProfiling.enabled = false
            release.complete(Unit)
            held.join()
            assertTrue(samples.isEmpty(), "the callback ran after profiling stopped")
        }

    @Test
    fun prefixSumRebuildRecordsTheDerivation() {
        InteractionProfiling.enabled = true
        val samples = mutableListOf<InteractionSample>()
        InteractionProfiling.onInteraction = { samples += it }
        val model =
            LazyListMeasuredScrollModel(
                LazyListState(),
                { 3 },
                { it.toLong() },
                { true },
                mutableStateMapOf(0L to 20, 1L to 30),
            )
        assertTrue(model.contentSize >= 0.0)
        val sample = samples.single()
        assertEquals("prefix_sum_rebuild", sample.name)
        assertTrue(sample.durationMs >= 0.0)
        assertEquals(3, sample.itemCount)
        assertEquals(InteractionProfiling.currentSession().runId, sample.runId)
    }
}
