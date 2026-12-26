package warlockfe.warlock3.compose.ui.window

import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.runtime.snapshots.SnapshotStateObserver
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.runBlocking
import warlockfe.warlock3.compose.desktop.ui.window.MeasuredScrollbarAdapter
import java.util.concurrent.Callable
import java.util.concurrent.Executors
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class LazyListMeasuredScrollModelTest {
    private val count = 14
    private val keys = List(count) { if (it == 5) null else 100L + it }
    private val rendered = List(count) { it % 4 != 2 }
    private val heights = mutableStateMapOf(100L to 20, 101L to 33, 102L to 17, 105L to 25, 107L to 29, 110L to 20)
    private val state = LazyListState(7, 3)

    private fun assertEquivalent(model: LazyListMeasuredScrollModel) {
        val avg = heights.values.filter { it > 0 }.let { if (it.isEmpty()) 0.0 else it.average() }
        val sums = DoubleArray(count + 1)
        for (i in 0 until count) if (rendered[i]) sums[i + 1] = keys[i]?.let { heights[it] }?.toDouble() ?: avg
        for (i in 0 until count) sums[i + 1] += sums[i]
        assertEquals(sums[count], model.contentSize, 1e-6)
        assertEquals(sums[state.firstVisibleItemIndex] + state.firstVisibleItemScrollOffset, model.scrollOffset, 1e-6)
        for (t in sums.toList() + listOf(-10.0, 242.0, sums[count] + 10.0) + (0 until count).map { (sums[it] + sums[it + 1]) / 2 }) {
            val i = (0 until count).firstOrNull { sums[it + 1] > t.coerceAtLeast(0.0) }
            assertEquals(i?.let { it to (t.coerceAtLeast(0.0) - sums[it]).toInt().coerceAtLeast(0) }, model.snapTarget(t))
        }
    }

    @Test
    fun geometryStaysEquivalentAcrossIncrementalAndExternalHeightUpdates() {
        val model = LazyListMeasuredScrollModel(state, { count }, { keys.getOrNull(it) }, { rendered[it] }, heights)
        assertEquivalent(model)
        assertEquals(1, model.geometryRebuilds)
        model.recordHeight(100L, 28)
        Snapshot.sendApplyNotifications()
        assertEquivalent(model)
        assertEquals(1, model.geometryRebuilds)
        assertEquals(11 to 25, model.snapTarget(242.0)) // fractional average lands just above 242
        heights[100L] = 31 // same-size overwrite after recordHeight committed geometry
        Snapshot.sendApplyNotifications()
        assertEquivalent(model)
        assertEquals(2, model.geometryRebuilds)
        model.recordHeight(103L, 41)
        model.recordHeight(102L, 55) // hidden row only moves the average
        model.recordHeight(105L, 31) // stale key only moves the average
        Snapshot.sendApplyNotifications()
        assertEquivalent(model)
        heights[108L] = 22 // direct map write takes the external-resync path
        Snapshot.sendApplyNotifications()
        assertEquivalent(model)
        assertEquals(3, model.geometryRebuilds)
        model.removeHeightsBefore(104L)
        Snapshot.sendApplyNotifications()
        assertEquivalent(model)
    }

    @Test
    fun scrollToPreservesLegacySnapDecisionAtViewportBoundary() {
        val thread = Executors.newSingleThreadExecutor()

        fun <T> call(action: () -> T): T = thread.submit(Callable(action)).get()
        val state = LazyListState(6, 0)
        val scene = call { ImageComposeScene(124, 124, Density(1f), coroutineContext = thread.asCoroutineDispatcher()) }
        try {
            call {
                scene.setContent {
                    LazyColumn(state = state, modifier = Modifier.fillMaxSize()) {
                        items(12) { BasicText("line $it", Modifier.fillMaxWidth().height(40.dp)) }
                    }
                }
                scene.render()
            }
            call {
                val heights = mutableStateMapOf(1000L to 20, 1001L to 21, 1002L to 21)
                val model = LazyListMeasuredScrollModel(state, { 12 }, { it.toLong() }, { true }, heights)
                assertEquals(124.0, model.viewportSize)
                assertEquals(124.0, model.scrollOffset) // tree groups six 62/3 estimates to 124.0
                runBlocking { model.scrollTo(0.0) }
                scene.render()
                assertEquals(0, state.firstVisibleItemIndex)
                assertEquals(0, state.firstVisibleItemScrollOffset)
                assertFalse(state.lastScrolledBackward, "legacy sequential sum exceeds the viewport and snaps")
            }
        } finally {
            call { scene.close() }
            thread.shutdown()
        }
    }

    @Test
    fun snapshotIsolationPreservesDiscardedAndOlderSnapshots() {
        val heights = mutableStateMapOf(0L to 10, 1L to 15)
        val model = LazyListMeasuredScrollModel(LazyListState(1, 0), { 2 }, { it.toLong() }, { true }, heights)
        model.recordHeight(1L, 20)
        Snapshot.sendApplyNotifications()
        assertEquals(30.0, model.contentSize)
        val discarded = Snapshot.takeMutableSnapshot()
        assertEquals(50.0, discarded.enter { model.recordHeight(0L, 30).let { model.contentSize } })
        discarded.dispose()
        assertEquals(10 to 30.0, heights[0L] to model.contentSize)
        val old = Snapshot.takeSnapshot()
        try {
            model.recordHeight(0L, 30)
            Snapshot.sendApplyNotifications()
            assertEquals(30.0 to 10.0, old.enter { model.contentSize to model.scrollOffset })
            assertEquals(50.0 to 30.0, model.contentSize to model.scrollOffset)
        } finally {
            old.dispose()
        }
    }

    @Test
    fun fiftyHeightUpdatesInLargeModelStayFastAndNotifyObserversWithoutRescanningLines() {
        val lineCount = 5_000
        var calls = 0
        val heights = mutableStateMapOf<Long, Int>()
        val keyAt = { i: Int -> i.toLong().also { calls++ } }
        val isRendered = { i: Int -> (i % 10 != 0).also { calls++ } }
        val model = Snapshot.withMutableSnapshot { LazyListMeasuredScrollModel(LazyListState(), { lineCount }, keyAt, isRendered, heights) }
        val adapter = MeasuredScrollbarAdapter(model)
        val observer = SnapshotStateObserver { it() }.apply { start() }
        try {
            var observedSize = -1.0
            var notifications = 0
            observer.observeReads("bar", { notifications++ }) { assertEquals(0.0, adapter.contentSize) }
            assertEquals(2 * lineCount, calls)
            assertEquals(1, model.geometryRebuilds)
            val startedAt = System.nanoTime()
            for (i in 0 until 50) {
                observer.observeReads("row", {}) { model.recordHeight((i * 6 + 1).toLong(), 12 + i % 9) }
                Snapshot.sendApplyNotifications()
                observer.observeReads("read", {}) { observedSize = adapter.contentSize + adapter.scrollOffset * 0 }
            }
            assertTrue((System.nanoTime() - startedAt) / 1_000_000.0 < 250.0)
            assertEquals(50, notifications, "height-only change must notify geometry observers")
            assertEquals(2 * lineCount, calls, "height updates must not rescan lines")
            assertEquals(1, model.geometryRebuilds, "height updates must not rebuild geometry")
            val expected =
                (0 until lineCount).sumOf {
                    if (it % 10 ==
                        0
                    ) {
                        0.0
                    } else {
                        heights[it.toLong()]?.toDouble() ?: heights.values.average()
                    }
                }
            assertEquals(expected, observedSize, 1e-4)
        } finally {
            observer.stop()
        }
    }
}
