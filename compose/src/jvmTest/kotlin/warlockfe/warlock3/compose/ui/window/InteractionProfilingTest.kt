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

        // Clearing the hook stops delivery even while profiling stays enabled.
        InteractionProfiling.onInteraction = null
        assertEquals(9, InteractionProfiling.measure("story_page_scroll", itemCount = 5) { 9 })
        assertTrue(InteractionProfiling.enabled)
        assertEquals(1, samples.size)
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
            InteractionProfiling.enabled = false
            InteractionProfiling.enabled = true
            assertTrue(InteractionProfiling.enabled)
            release.complete(Unit)
            held.join()
            assertTrue(samples.isEmpty(), "a measurement from the stopped run was reported to the new run")

            InteractionProfiling.measure("story_page_scroll", itemCount = 5) {}
            assertEquals("story_page_scroll", samples.single().name)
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
        val measuredHeights = mutableStateMapOf(0L to 20, 1L to 30)
        val model =
            LazyListMeasuredScrollModel(
                LazyListState(),
                { 3 },
                { it.toLong() },
                { true },
                measuredHeights,
            )
        // First read primes the cache: 20 + 30 + avg(25) = 75.
        assertEquals(75.0, model.contentSize)
        val initial = samples.single()
        assertEquals("prefix_sum_rebuild", initial.name)
        assertTrue(initial.durationMs >= 0.0)
        assertEquals(3, initial.itemCount)

        // Unchanged inputs hit the cache without emitting another sample.
        assertEquals(75.0, model.contentSize)
        assertEquals(1, samples.size)

        // Mutate a measured height and flush snapshot notifications so prefixSums invalidates.
        measuredHeights[0L] = 50
        Snapshot.sendApplyNotifications()
        // Next read returns 50 + 30 + avg(40) = 120 and records the rebuild.
        assertEquals(120.0, model.contentSize)
        assertEquals(2, samples.size)
        val rebuilt = samples.last()
        assertEquals("prefix_sum_rebuild", rebuilt.name)
        assertTrue(rebuilt.durationMs >= 0.0)
        assertEquals(3, rebuilt.itemCount)
    }
}
