package warlockfe.warlock3.compose.ui.window

import androidx.compose.foundation.gestures.scrollBy
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.runtime.Stable
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.snapshots.Snapshot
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
 * Each rendered row contributes to one of two Fenwick trees: its measured height, or a fallback row
 * weighted by the running average, so recording one row's height is an O(log N) point update that
 * never rescans the buffer.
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

    /** A queryable geometry snapshot; [revision] makes derived readers observe geometry changes. */
    private class Geometry(
        val revision: Long,
        val layout: Layout,
        val measuredSum: Long,
        val measuredCount: Int,
        val measuredTree: DoubleArray,
        val fallbackTree: DoubleArray,
        val keyToIndex: Map<Long, Int>,
    ) {
        val count: Int
            get() = layout.count

        val averageHeight: Double
            get() = if (measuredCount == 0) 0.0 else measuredSum.toDouble() / measuredCount

        fun prefixHeight(index: Int): Double {
            var i = index.coerceIn(0, count)
            var measured = 0.0
            var fallback = 0.0
            while (i > 0) {
                measured += measuredTree[i]
                fallback += fallbackTree[i]
                i -= i and -i
            }
            val fallbackHeight = if (measuredCount == 0 || fallback == 0.0) 0.0 else averageHeight * fallback
            return measured + fallbackHeight
        }

        override fun equals(other: Any?): Boolean = other is Geometry && other.revision == revision

        override fun hashCode(): Int = revision.hashCode()
    }

    // Visibility per index, independent of heights so recording one never rescans the buffer.
    private val layout =
        derivedStateOf {
            val count = itemCount()
            Layout(count, LongArray(count) { keyAt(it) ?: NO_KEY }, BooleanArray(count) { isRendered(it) })
        }

    private var syncedLayout: Layout? = null

    // Height each key had before the not-yet-synced global writes; comparing against
    // measuredHeights keeps a discarded snapshot's write out of the trees.
    private val pendingFrom = HashMap<Long, Int?>()

    // A write made inside an isolated snapshot cannot be tracked by pendingFrom (the snapshot can
    // roll back), so the next global read rebuilds from the map instead of trusting deltas.
    private var rebuildAfterSnapshotWrite = false

    private var keyToIndex: Map<Long, Int> = emptyMap()
    private var measuredSum = 0L
    private var measuredCount = 0
    private var measuredTree = DoubleArray(1)
    private var fallbackTree = DoubleArray(1)
    private var revision = 0L

    // Captured outside any isolated snapshot so derived calculations (which Compose runs inside a
    // transparent snapshot of their own) can still tell a global read from a snapshot read.
    private var globalSnapshot: Snapshot? = Snapshot.current.takeIf { !Snapshot.isInSnapshot }

    /** Number of full O(N) geometry builds; exposed to tests so an O(N) regression is visible. */
    internal var geometryRebuilds: Int = 0
        private set

    private val geometry =
        derivedStateOf {
            // Subscribe to height writes (including direct map writes) without walking the map.
            val mapSize = measuredHeights.size
            val current = layout.value
            InteractionProfiling.measure("prefix_sum_rebuild", itemCount = current.count) {
                if (isGlobalSnapshot()) {
                    synchronizeGeometry(current, mapSize)
                } else {
                    // Isolated snapshots can roll back their writes, so their view must not mutate
                    // the shared trees or pending deltas; build a geometry bound to this snapshot.
                    computeGeometry(current, mapSize)
                }
            }
        }

    private fun refreshGlobalSnapshot() {
        if (!Snapshot.isInSnapshot) globalSnapshot = Snapshot.current
    }

    private fun isGlobalSnapshot(): Boolean {
        val global = globalSnapshot ?: return false
        return Snapshot.current.snapshotId == global.snapshotId
    }

    private fun currentGeometry(): Geometry {
        refreshGlobalSnapshot()
        return geometry.value
    }

    private fun synchronizeGeometry(
        layout: Layout,
        mapSize: Int,
    ): Geometry {
        val rebuild = syncedLayout !== layout || pendingFrom.isEmpty() || rebuildAfterSnapshotWrite
        val result =
            if (rebuild) {
                val rebuilt = computeGeometry(layout, mapSize)
                keyToIndex = rebuilt.keyToIndex
                measuredSum = rebuilt.measuredSum
                measuredCount = rebuilt.measuredCount
                measuredTree = rebuilt.measuredTree
                fallbackTree = rebuilt.fallbackTree
                rebuildAfterSnapshotWrite = false
                rebuilt
            } else {
                applyPendingChanges()
                Geometry(
                    revision = ++revision,
                    layout = layout,
                    measuredSum = measuredSum,
                    measuredCount = measuredCount,
                    measuredTree = measuredTree,
                    fallbackTree = fallbackTree,
                    keyToIndex = keyToIndex,
                )
            }
        syncedLayout = layout
        pendingFrom.clear()
        return result
    }

    private fun computeGeometry(
        layout: Layout,
        mapSize: Int,
    ): Geometry {
        val count = layout.count
        val newMeasuredTree = DoubleArray(count + 1)
        val newFallbackTree = DoubleArray(count + 1)
        var sum = 0L
        var positiveCount = 0
        for (height in measuredHeights.values) {
            if (height > 0) {
                sum += height
                positiveCount++
            }
        }
        val index = HashMap<Long, Int>(maxOf(count, mapSize))
        for (i in 0 until count) {
            if (!layout.rendered[i]) continue
            val key = layout.keys[i]
            val height = if (key != NO_KEY) measuredHeights[key] else null
            if (key != NO_KEY) index[key] = i
            if (height != null) newMeasuredTree[i + 1] = height.toDouble() else newFallbackTree[i + 1] = 1.0
        }
        for (i in 1..count) {
            val parent = i + (i and -i)
            if (parent <= count) {
                newMeasuredTree[parent] += newMeasuredTree[i]
                newFallbackTree[parent] += newFallbackTree[i]
            }
        }
        geometryRebuilds++
        return Geometry(++revision, layout, sum, positiveCount, newMeasuredTree, newFallbackTree, index)
    }

    /** Records [height] for [serialNumber] with an O(log N) tree update instead of a rebuild. */
    fun recordHeight(
        serialNumber: Long,
        height: Int,
    ) {
        if (height <= 0) return
        val previous = measuredHeights[serialNumber]
        if (previous == height) return
        refreshGlobalSnapshot()
        if (!isGlobalSnapshot()) {
            rebuildAfterSnapshotWrite = true
        } else if (serialNumber !in pendingFrom) {
            pendingFrom[serialNumber] = previous
        }
        measuredHeights[serialNumber] = height
    }

    /** Drops cached heights for lines that have left the buffer. */
    fun removeHeightsBefore(oldestSerial: Long) {
        refreshGlobalSnapshot()
        val isolated = !isGlobalSnapshot()
        for (key in measuredHeights.keys.filter { it < oldestSerial }) {
            val removed = measuredHeights.remove(key) ?: continue
            if (isolated) {
                rebuildAfterSnapshotWrite = true
            } else if (key !in pendingFrom) {
                pendingFrom[key] = removed
            }
        }
    }

    private fun applyPendingChanges() {
        for ((key, before) in pendingFrom) {
            val after = measuredHeights[key]
            if (before == after) continue
            if (before != null && before > 0) measuredSum -= before
            if (before != null && before > 0) measuredCount--
            if (after != null && after > 0) measuredSum += after
            if (after != null && after > 0) measuredCount++
            val i = keyToIndex[key] ?: continue
            val measuredDelta = (after ?: 0) - (before ?: 0)
            if (measuredDelta != 0) add(measuredTree, i, measuredDelta.toDouble())
            val fallbackDelta = (if (after == null) 1.0 else 0.0) - (if (before == null) 1.0 else 0.0)
            if (fallbackDelta != 0.0) add(fallbackTree, i, fallbackDelta)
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

    /** Total height of the content, summing measured heights and estimating the rest. */
    val contentSize: Double
        get() {
            val geometry = currentGeometry()
            // Content padding is read live here (cheap, and changes only on a relayout) rather than
            // inside the prefix-sum derivation, so that scrolling does not invalidate the sums. This
            // matches the stock adapter, which adds beforeContentPadding + afterContentPadding so the
            // scrollable range (contentSize - viewportSize) reaches the list's true bottom.
            val info = state.layoutInfo
            return geometry.prefixHeight(geometry.count) + info.beforeContentPadding + info.afterContentPadding
        }

    val viewportSize: Double
        get() {
            val info = state.layoutInfo
            return (info.viewportEndOffset - info.viewportStartOffset).toDouble()
        }

    /** Distance from the top of the content to the top of the viewport. */
    val scrollOffset: Double
        get() {
            val geometry = currentGeometry()
            val first = state.firstVisibleItemIndex.coerceIn(0, geometry.count)
            return geometry.prefixHeight(first) + state.firstVisibleItemScrollOffset
        }

    /** The row and offset [snapTo] would jump to for [scrollOffset], or null for the last row. */
    internal fun snapTarget(scrollOffset: Double): SnapTarget? {
        val geometry = currentGeometry()
        val current = geometry.layout.takeIf { it.count > 0 } ?: return null
        val target = scrollOffset.coerceAtLeast(0.0)
        val average = geometry.averageHeight
        var total = 0.0
        for (i in 0 until current.count) {
            if (!current.rendered[i]) continue
            val before = total
            val key = current.keys[i]
            total += if (key == NO_KEY) average else measuredHeights[key]?.toDouble() ?: average
            if (total > target) return SnapTarget(i, (target - before).toInt().coerceAtLeast(0))
        }
        return null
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
        } else {
            val count = currentGeometry().count
            if (count > 0) state.scrollToItem(count - 1)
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
