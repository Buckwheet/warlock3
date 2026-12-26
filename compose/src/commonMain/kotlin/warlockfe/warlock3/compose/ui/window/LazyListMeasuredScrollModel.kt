package warlockfe.warlock3.compose.ui.window

import androidx.compose.foundation.gestures.scrollBy
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.runtime.Stable
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.snapshots.SnapshotStateMap
import kotlin.math.abs

/**
 * Tracks the measured pixel height of every line in a stream [androidx.compose.foundation.lazy.LazyColumn]
 * so a scrollbar can derive an exact content size and scroll offset instead of extrapolating from the
 * average height of the items that happen to be on screen.
 *
 * The stock lazy-list scrollbar adapter has no choice but to estimate: it only knows the items the
 * list has currently laid out, so it sets `contentSize = averageVisibleItemHeight * itemCount`. When
 * lines wrap to wildly different heights, that average shifts every time you drag into a taller or
 * shorter region, so the computed content size (and therefore the thumb height) jumps around. By
 * caching the real height of each line as it scrolls into view, regions contribute their exact
 * height; a line that has never been rendered falls back to the running average.
 *
 * That average is the mean of every height measured so far, not of the items currently on screen,
 * which is what keeps it stable: dragging into a region of tall lines does not move it, because
 * those lines' real heights join the pool as soon as they render. Heights are only ever recorded as
 * a side effect of a row being laid out, so the cache costs nothing to fill.
 *
 * Heights are keyed by [StreamLine.serialNumber] (stable across buffer trimming and re-filtering)
 * rather than by list index, which shifts whenever the scrollback buffer drops its oldest lines.
 *
 * Each rendered row contributes to one of two Fenwick trees: its measured height, or a fallback
 * count weighted by the running-average height. A single line's height changing is therefore an
 * O(log N) point update, and a new row height never rescans `isRendered` over the buffer because
 * visibility is derived separately. `contentSize`, `scrollOffset` and snapping stay exact.
 *
 * @param state the backing list state.
 * @param itemCount current number of lines (must match the lazy list's item count).
 * @param keyAt stable serial number of the line at an index, or null if out of range.
 * @param isRendered whether the line at an index paints a non-zero-height row (see
 *   [rendersContent]); hidden/collapsed lines occupy a zero-height slot and must contribute 0.
 * @param measuredHeights cache of measured heights by serial number, populated by the caller as
 *   items are laid out. Keep it across width and style changes: those leave entries stale by
 *   whatever the re-wrap changed, which still estimates far better than having no height at all, and
 *   each stale entry is corrected the next time its line renders. Recreate it only when serial
 *   numbers restart (a buffer clear), where stale entries would be attributed to the wrong lines.
 */
@Stable
class LazyListMeasuredScrollModel(
    private val state: LazyListState,
    private val itemCount: () -> Int,
    private val keyAt: (index: Int) -> Long?,
    private val isRendered: (index: Int) -> Boolean,
    private val measuredHeights: SnapshotStateMap<Long, Int>,
) {
    private class Layout(
        val count: Int,
        val keys: LongArray,
        val rendered: BooleanArray,
    )

    private class HeightChange(
        val key: Long,
        val oldHeight: Int?,
        val newHeight: Int?,
    )

    /** Visibility per index, independent of heights so recording one never rescans the buffer. */
    private val layout =
        derivedStateOf {
            val count = itemCount()
            val keys = LongArray(count)
            val rendered = BooleanArray(count)
            for (i in 0 until count) {
                keys[i] = keyAt(i) ?: NO_KEY
                rendered[i] = isRendered(i)
            }
            Layout(count, keys, rendered)
        }

    private var syncedLayout: Layout? = null
    private val pendingChanges = ArrayList<HeightChange>()
    private var keyToIndex: Map<Long, Int> = emptyMap()

    // Running mean of all positive heights in measuredHeights, O(1) per change.
    private var measuredSum = 0L
    private var measuredCount = 0

    // Fenwick trees (1-based) over the current layout: measured heights and fallback row counts.
    private var measuredTree = DoubleArray(1)
    private var fallbackTree = IntArray(1)
    private var measuredTotal = 0.0
    private var fallbackCount = 0
    private var currentCount = 0
    private var geometryRevision = 0L

    /**
     * Geometry snapshot version. Recomputes on layout changes, height changes, or external map
     * writes; repeated `contentSize` / `scrollOffset` reads during scrolling are cache hits.
     */
    private val geometry =
        derivedStateOf {
            val count = itemCount()
            // Subscribe to height writes (including direct map writes) without walking the map.
            val mapSize = measuredHeights.size
            InteractionProfiling.measure("prefix_sum_rebuild", itemCount = count) {
                syncGeometry(layout.value, mapSize)
            }
            ++geometryRevision
        }

    /**
     * Records the measured height of [serialNumber]. The row measurer calls this so a newly visible
     * line updates the geometry incrementally instead of forcing a full-buffer rebuild; direct map
     * writes still work but rescan.
     */
    fun recordHeight(
        serialNumber: Long,
        height: Int,
    ) {
        if (height <= 0) return
        val previous = measuredHeights[serialNumber]
        if (previous == height) return
        measuredHeights[serialNumber] = height
        pendingChanges += HeightChange(serialNumber, previous, height)
    }

    /** Drops cached heights for lines that have left the buffer. */
    fun removeHeightsBefore(oldestSerial: Long) {
        for (key in measuredHeights.keys.filter { it < oldestSerial }) {
            val removed = measuredHeights.remove(key) ?: continue
            pendingChanges += HeightChange(key, removed, null)
        }
    }

    private fun syncGeometry(
        layout: Layout,
        mapSize: Int,
    ) {
        when {
            syncedLayout !== layout -> rebuildGeometry(layout, mapSize)

            pendingChanges.isNotEmpty() -> applyPendingChanges()

            // A map change we were not told about (a direct write); rescan to stay exact.
            else -> rebuildGeometry(layout, mapSize)
        }
        syncedLayout = layout
        currentCount = layout.count
        pendingChanges.clear()
    }

    private fun rebuildGeometry(
        layout: Layout,
        mapSize: Int,
    ) {
        val count = layout.count
        val newMeasuredTree = DoubleArray(count + 1)
        val newFallbackTree = IntArray(count + 1)
        var sum = 0L
        var positiveCount = 0
        for (height in measuredHeights.values) {
            if (height > 0) {
                sum += height
                positiveCount++
            }
        }
        val index = HashMap<Long, Int>(maxOf(count, mapSize))
        var total = 0.0
        var fallback = 0
        for (i in 0 until count) {
            if (!layout.rendered[i]) continue
            val key = layout.keys[i]
            val height = if (key != NO_KEY) measuredHeights[key] else null
            if (key != NO_KEY) index[key] = i
            if (height != null) {
                newMeasuredTree[i + 1] = height.toDouble()
                total += height
            } else {
                newFallbackTree[i + 1] = 1
                fallback++
            }
        }
        for (i in 1..count) {
            val parent = i + (i and -i)
            if (parent <= count) {
                newMeasuredTree[parent] += newMeasuredTree[i]
                newFallbackTree[parent] += newFallbackTree[i]
            }
        }
        keyToIndex = index
        measuredSum = sum
        measuredCount = positiveCount
        measuredTree = newMeasuredTree
        fallbackTree = newFallbackTree
        measuredTotal = total
        fallbackCount = fallback
    }

    private fun applyPendingChanges() {
        for (change in pendingChanges) {
            val oldHeight = change.oldHeight
            val newHeight = change.newHeight
            if (oldHeight != null && oldHeight > 0) {
                measuredSum -= oldHeight
                measuredCount--
            }
            if (newHeight != null && newHeight > 0) {
                measuredSum += newHeight
                measuredCount++
            }
            if (oldHeight == newHeight) continue
            val index = keyToIndex[change.key] ?: continue
            when {
                oldHeight != null && newHeight != null -> {
                    val delta = newHeight.toDouble() - oldHeight
                    if (delta != 0.0) {
                        add(measuredTree, index, delta)
                        measuredTotal += delta
                    }
                }

                oldHeight != null -> {
                    add(measuredTree, index, -oldHeight.toDouble())
                    measuredTotal -= oldHeight
                    add(fallbackTree, index, 1)
                    fallbackCount++
                }

                newHeight != null -> {
                    add(measuredTree, index, newHeight.toDouble())
                    measuredTotal += newHeight
                    add(fallbackTree, index, -1)
                    fallbackCount--
                }
            }
        }
    }

    private fun add(
        tree: DoubleArray,
        index: Int,
        delta: Double,
    ) {
        var i = index + 1
        while (i < tree.size) {
            tree[i] += delta
            i += i and -i
        }
    }

    private fun add(
        tree: IntArray,
        index: Int,
        delta: Int,
    ) {
        var i = index + 1
        while (i < tree.size) {
            tree[i] += delta
            i += i and -i
        }
    }

    private fun fallbackHeight(rows: Int): Double =
        if (measuredCount == 0 || rows == 0) 0.0 else measuredSum.toDouble() * rows / measuredCount

    private fun prefixHeight(index: Int): Double {
        var i = index.coerceIn(0, currentCount)
        var measured = 0.0
        var fallback = 0
        while (i > 0) {
            measured += measuredTree[i]
            fallback += fallbackTree[i]
            i -= i and -i
        }
        return measured + fallbackHeight(fallback)
    }

    /** Total height of the content, summing measured heights and estimating the rest. */
    val contentSize: Double
        get() {
            geometry.value
            // Content padding is read live here (cheap, and changes only on a relayout) rather than
            // inside the geometry derivation, so that scrolling does not invalidate the sums. This
            // matches the stock adapter, which adds beforeContentPadding + afterContentPadding so the
            // scrollable range (contentSize - viewportSize) reaches the list's true bottom.
            val info = state.layoutInfo
            return measuredTotal + fallbackHeight(fallbackCount) + info.beforeContentPadding + info.afterContentPadding
        }

    val viewportSize: Double
        get() {
            val info = state.layoutInfo
            return (info.viewportEndOffset - info.viewportStartOffset).toDouble()
        }

    /** Distance from the top of the content to the top of the viewport. */
    val scrollOffset: Double
        get() {
            geometry.value
            val first = state.firstVisibleItemIndex.coerceIn(0, currentCount)
            return prefixHeight(first) + state.firstVisibleItemScrollOffset
        }

    private fun findSnapTarget(target: Double): SnapTarget? {
        if (currentCount <= 0) return null
        var index = 0
        var measured = 0.0
        var fallback = 0
        var step = 1
        while (step <= currentCount / 2) step = step shl 1
        while (step >= 1) {
            val next = index + step
            if (next <= currentCount) {
                val nextMeasured = measured + measuredTree[next]
                val nextFallback = fallback + fallbackTree[next]
                if (nextMeasured + fallbackHeight(nextFallback) <= target) {
                    index = next
                    measured = nextMeasured
                    fallback = nextFallback
                }
            }
            step = step shr 1
        }
        // Matches a linear scan for the first prefix > target: past the end snaps to the last row.
        if (index >= currentCount) return null
        return SnapTarget(index, (target - (measured + fallbackHeight(fallback))).toInt().coerceAtLeast(0))
    }

    /** The row and offset [snapTo] would jump to for [scrollOffset], or null for the last row. */
    internal fun snapTarget(scrollOffset: Double): SnapTarget? {
        geometry.value
        return findSnapTarget(scrollOffset.coerceAtLeast(0.0))
    }

    /** Jump so the content top sits [scrollOffset] pixels above the viewport top. */
    suspend fun scrollTo(scrollOffset: Double) {
        // For moves within a viewport, scroll incrementally through the list's own scrollBy instead of
        // snapping to a computed item. snapToItemIndex (used by scrollToItem) bypasses ScrollScope's
        // scrollBy, so it never sets the list's lastScrolledBackward/Forward flags that the sticky
        // auto-scroll keys on; a thumb drag would then leave "sticky" engaged and let the next incoming
        // line yank the view back to the bottom. scrollBy also keeps the motion smooth across lines of
        // differing height. Snap only for jumps larger than a viewport (track clicks, dragging across
        // the whole track), where an incremental scroll would be needlessly slow. This mirrors the
        // stock lazy-list scrollbar adapter.
        val distance = scrollOffset - this.scrollOffset
        if (abs(distance) <= viewportSize) {
            state.scrollBy(distance.toFloat())
        } else {
            snapTo(scrollOffset)
        }
    }

    private suspend fun snapTo(scrollOffset: Double) {
        val target = snapTarget(scrollOffset)
        if (target != null) {
            state.scrollToItem(target.index, target.offset)
        } else if (currentCount > 0) {
            state.scrollToItem(currentCount - 1)
        }
    }

    private companion object {
        const val NO_KEY = Long.MIN_VALUE
    }
}

/** The row [LazyListMeasuredScrollModel] snaps to: [index] and the pixel [offset] into that row. */
internal data class SnapTarget(
    val index: Int,
    val offset: Int,
)
