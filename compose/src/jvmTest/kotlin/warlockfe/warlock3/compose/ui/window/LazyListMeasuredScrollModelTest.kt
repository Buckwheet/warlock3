package warlockfe.warlock3.compose.ui.window

import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.snapshots.Snapshot
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class LazyListMeasuredScrollModelTest {
    @Test
    fun geometryStaysEquivalentAcrossIncrementalAndExternalHeightUpdates() {
        val count = 14
        val keys = List(count) { index -> if (index == 5) null else 100L + index }
        val rendered = List(count) { index -> index % 4 != 2 }
        val heights =
            mutableStateMapOf(
                100L to 20,
                101L to 33,
                102L to 17, // hidden row: still contributes to the running average
                105L to 25, // stale key with no current row
                107L to 29,
                110L to 20,
            )
        val state = LazyListState(firstVisibleItemIndex = 7, firstVisibleItemScrollOffset = 3)
        val model =
            LazyListMeasuredScrollModel(
                state = state,
                itemCount = { count },
                keyAt = { index -> keys.getOrNull(index) },
                isRendered = { index -> rendered[index] },
                measuredHeights = heights,
            )

        fun assertEquivalent() {
            val reference = ReferenceGeometry(count, keys, rendered, heights.toMap())
            assertEquals(reference.contentSize, model.contentSize, 1e-6)
            assertEquals(
                reference.scrollOffset(state.firstVisibleItemIndex, state.firstVisibleItemScrollOffset),
                model.scrollOffset,
                1e-6,
            )
            for (target in reference.snapTargets()) {
                assertEquals(
                    reference.snapTarget(target),
                    model.snapTarget(target),
                    "snap target for scroll offset $target",
                )
            }
        }

        assertEquivalent()

        // With integer heights every prefix boundary is exactly representable, so check snapping at
        // the boundaries themselves as well as between them.
        val initialReference = ReferenceGeometry(count, keys, rendered, heights.toMap())
        for (boundary in 0..count) {
            val target = initialReference.boundary(boundary)
            assertEquals(
                initialReference.snapTarget(target),
                model.snapTarget(target),
                "initial snap boundary $boundary",
            )
        }

        model.recordHeight(100L, 28)
        Snapshot.sendApplyNotifications()
        assertEquivalent()

        model.recordHeight(103L, 41) // an unmeasured rendered row becomes measured
        Snapshot.sendApplyNotifications()
        assertEquivalent()

        model.recordHeight(102L, 55) // hidden row height update only moves the average
        Snapshot.sendApplyNotifications()
        assertEquivalent()

        model.recordHeight(105L, 31) // stale key height update only moves the average
        Snapshot.sendApplyNotifications()
        assertEquivalent()

        heights[108L] = 22 // direct map write takes the external-resync path
        Snapshot.sendApplyNotifications()
        assertEquivalent()

        model.removeHeightsBefore(104L)
        Snapshot.sendApplyNotifications()
        assertEquivalent()
    }

    @Test
    fun fiftyHeightUpdatesInLargeModelStayFastAndDoNotRescanLines() {
        val lineCount = 5_000
        var keyAtCalls = 0
        var renderedCalls = 0
        val heights = mutableStateMapOf<Long, Int>()
        val model =
            LazyListMeasuredScrollModel(
                state = LazyListState(),
                itemCount = { lineCount },
                keyAt = { index ->
                    keyAtCalls++
                    index.toLong()
                },
                isRendered = { index ->
                    renderedCalls++
                    index % 10 != 0
                },
                measuredHeights = heights,
            )
        assertEquals(0.0, model.contentSize)
        assertEquals(lineCount, keyAtCalls)
        assertEquals(lineCount, renderedCalls)

        val startedAt = System.nanoTime()
        for (i in 0 until 50) {
            val index = i * 6 + 1 // always a rendered row (6i + 1 is never a multiple of 10)
            model.recordHeight(index.toLong(), 12 + i % 9)
            Snapshot.sendApplyNotifications()
            model.contentSize
        }
        val elapsedMs = (System.nanoTime() - startedAt) / 1_000_000.0

        assertEquals(lineCount, keyAtCalls, "height updates must not rescan keys over the buffer")
        assertEquals(lineCount, renderedCalls, "height updates must not rescan rendered visibility")
        assertTrue(
            elapsedMs < 250.0,
            "50 incremental height updates in a $lineCount-line model took $elapsedMs ms",
        )

        val average =
            heights.values
                .filter { it > 0 }
                .sum()
                .toDouble() / heights.size
        val expected =
            (0 until lineCount).sumOf { index ->
                if (index % 10 == 0) {
                    0.0
                } else {
                    heights[index.toLong()]?.toDouble() ?: average
                }
            }
        assertEquals(expected, model.contentSize, 1e-4)
    }

    private class ReferenceGeometry(
        private val count: Int,
        private val keys: List<Long?>,
        private val rendered: List<Boolean>,
        private val heights: Map<Long, Int>,
    ) {
        private val sums: DoubleArray
        val contentSize: Double

        init {
            var sum = 0L
            var positiveCount = 0
            for (height in heights.values) {
                if (height > 0) {
                    sum += height
                    positiveCount++
                }
            }
            val average = if (positiveCount == 0) 0.0 else sum.toDouble() / positiveCount
            sums = DoubleArray(count + 1)
            var total = 0.0
            for (i in 0 until count) {
                sums[i] = total
                if (rendered[i]) {
                    val key = keys[i]
                    total += if (key == null) average else heights[key]?.toDouble() ?: average
                }
            }
            sums[count] = total
            contentSize = total
        }

        fun scrollOffset(
            firstVisibleIndex: Int,
            firstVisibleScrollOffset: Int,
        ): Double = sums[firstVisibleIndex.coerceIn(0, count)] + firstVisibleScrollOffset

        fun boundary(index: Int): Double = sums[index]

        fun snapTargets(): List<Double> {
            val boundaries = sums.toList()
            val candidates =
                buildList {
                    add(-10.0)
                    add(0.0)
                    add(contentSize - 0.5)
                    add(contentSize + 10.0)
                    for (i in 0 until count) {
                        add(sums[i] + 0.5)
                        add((sums[i] + sums[i + 1]) / 2)
                    }
                }
            // A fractional average rounds differently when summed sequentially vs. grouped, so
            // compare targets away from exact row boundaries; 0 and offsets are exact.
            return candidates
                .filter { target -> target <= 0.0 || boundaries.none { abs(target - it) < 1e-9 } }
                .distinct()
        }

        fun snapTarget(scrollOffset: Double): SnapTarget? {
            if (count <= 0) return null
            val target = scrollOffset.coerceAtLeast(0.0)
            for (i in 0 until count) {
                if (sums[i + 1] > target) {
                    return SnapTarget(i, (target - sums[i]).toInt().coerceAtLeast(0))
                }
            }
            return null
        }
    }
}
