package warlockfe.warlock3.compose.ui.window

import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.runtime.snapshots.SnapshotStateObserver
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class LazyListMeasuredScrollModelTest {
    private val count = 14
    private val keys = List(count) { if (it == 5) null else 100L + it }
    private val rendered = List(count) { it % 4 != 2 }
    private val heights = mutableStateMapOf(100L to 20, 101L to 33, 102L to 17, 105L to 25, 107L to 29, 110L to 20)
    private val state = LazyListState(7, 3)

    private fun reference(heights: Map<Long, Int>): DoubleArray {
        val known = heights.values.filter { it > 0 }
        val average = if (known.isEmpty()) 0.0 else known.sum().toDouble() / known.size
        val sums = DoubleArray(count + 1)
        for (i in 0 until count) if (rendered[i]) sums[i + 1] = keys[i]?.let { heights[it] }?.toDouble() ?: average
        for (i in 0 until count) sums[i + 1] += sums[i]
        return sums
    }

    private fun assertEquivalent(model: LazyListMeasuredScrollModel) {
        val sums = reference(heights)
        assertEquals(sums[count], model.contentSize, 1e-6)
        assertEquals(sums[state.firstVisibleItemIndex] + state.firstVisibleItemScrollOffset, model.scrollOffset, 1e-6)

        fun snap(offset: Double): SnapTarget? {
            val target = offset.coerceAtLeast(0.0)
            val i = (0 until count).firstOrNull { sums[it + 1] > target } ?: return null
            return SnapTarget(i, (target - sums[i]).toInt().coerceAtLeast(0))
        }
        val targets = sums.toList() + listOf(-10.0, 0.0, 242.0, sums[count] + 10.0) + (0 until count).map { (sums[it] + sums[it + 1]) / 2 }
        for (t in targets) assertEquals(snap(t), model.snapTarget(t), "snap target for $t")
    }

    @Test
    fun geometryStaysEquivalentAcrossIncrementalAndExternalHeightUpdates() {
        val model = LazyListMeasuredScrollModel(state, { count }, { keys.getOrNull(it) }, { rendered[it] }, heights)
        assertEquivalent(model)
        val initialRebuilds = model.geometryRebuilds
        assertEquals(1, initialRebuilds)

        model.recordHeight(100L, 28)
        Snapshot.sendApplyNotifications()
        assertEquivalent(model)
        assertEquals(initialRebuilds, model.geometryRebuilds)
        // Fractional average: sequential accumulation lands just above 242, so row 11 wins.
        assertEquals(SnapTarget(11, 25), model.snapTarget(242.0))

        model.recordHeight(103L, 41) // unmeasured rendered row becomes measured
        model.recordHeight(102L, 55) // hidden row only moves the average
        model.recordHeight(105L, 31) // stale key only moves the average
        Snapshot.sendApplyNotifications()
        assertEquivalent(model)

        heights[108L] = 22 // direct map write takes the external-resync path
        Snapshot.sendApplyNotifications()
        assertEquivalent(model)
        assertEquals(initialRebuilds + 1, model.geometryRebuilds)

        model.removeHeightsBefore(104L)
        Snapshot.sendApplyNotifications()
        assertEquivalent(model)
    }

    @Test
    fun discardedSnapshotDoesNotLeaveHeightDeltaOrSpeculativeGeometry() {
        val heights = mutableStateMapOf(0L to 10, 1L to 20)
        val model = LazyListMeasuredScrollModel(LazyListState(), { 2 }, { it.toLong() }, { true }, heights)
        assertEquals(30.0, model.contentSize)
        val discarded = Snapshot.takeMutableSnapshot()
        val speculative =
            discarded.enter {
                model.recordHeight(0L, 30)
                model.contentSize
            }
        discarded.dispose()
        assertEquals(10, heights[0L])
        assertEquals(50.0, speculative)
        assertEquals(30.0, model.contentSize)
        model.recordHeight(1L, 40)
        Snapshot.sendApplyNotifications()
        assertEquals(50.0, model.contentSize)
    }

    @Test
    fun geometryObserverIsNotifiedWhenOnlyAHeightChanges() {
        val heights = mutableStateMapOf(0L to 10, 1L to 20)
        var layoutCalls = 0
        val model =
            LazyListMeasuredScrollModel(
                LazyListState(),
                { 2 },
                { it.toLong().also { layoutCalls++ } },
                { true.also { layoutCalls++ } },
                heights,
            )
        val observer = SnapshotStateObserver { it() }
        observer.start()
        try {
            var notifications = 0
            var contentSize = 0.0
            observer.observeReads(Unit, { _ -> notifications++ }) { contentSize = model.contentSize }
            assertEquals(30.0, contentSize)
            val layoutCallsBefore = layoutCalls
            model.recordHeight(0L, 25)
            Snapshot.sendApplyNotifications()
            assertEquals(1, notifications)
            assertEquals(layoutCallsBefore, layoutCalls, "height-only change must not invalidate layout")
            assertEquals(45.0, model.contentSize)
        } finally {
            observer.stop()
        }
    }

    @Test
    fun fiftyHeightUpdatesInLargeModelStayFastAndDoNotRescanLines() {
        val lineCount = 5_000
        var calls = 0
        val heights = mutableStateMapOf<Long, Int>()
        val keyAt = { index: Int -> index.toLong().also { calls++ } }
        val isRendered = { index: Int -> (index % 10 != 0).also { calls++ } }
        val model = LazyListMeasuredScrollModel(LazyListState(), { lineCount }, keyAt, isRendered, heights)
        assertEquals(0.0, model.contentSize)
        assertEquals(2 * lineCount, calls)
        val warmUpRebuilds = model.geometryRebuilds
        assertEquals(1, warmUpRebuilds)
        val startedAt = System.nanoTime()
        for (i in 0 until 50) {
            model.recordHeight((i * 6 + 1).toLong(), 12 + i % 9) // always a rendered row
            Snapshot.sendApplyNotifications()
            model.contentSize
        }
        val elapsedMs = (System.nanoTime() - startedAt) / 1_000_000.0
        assertEquals(2 * lineCount, calls, "height updates must not rescan lines")
        assertEquals(warmUpRebuilds, model.geometryRebuilds, "height updates must not rebuild geometry")
        assertTrue(elapsedMs < 250.0, "50 incremental height updates took $elapsedMs ms")
        val average = heights.values.sum().toDouble() / heights.size
        val expected = (0 until lineCount).sumOf { if (it % 10 == 0) 0.0 else heights[it.toLong()]?.toDouble() ?: average }
        assertEquals(expected, model.contentSize, 1e-4)
    }
}
