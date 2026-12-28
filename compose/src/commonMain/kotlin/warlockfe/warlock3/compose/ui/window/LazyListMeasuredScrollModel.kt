package warlockfe.warlock3.compose.ui.window

import androidx.compose.foundation.gestures.scrollBy
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.runtime.Stable
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.snapshots.SnapshotStateMap
import kotlin.math.abs

private const val NO_KEY = Long.MIN_VALUE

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
 * Each rendered row contributes to a persistent segment tree, so recording one row's height is an
 * O(log N) path copy that never rescans the buffer or mutates older snapshots.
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
    private val onUserScrollBackward: () -> Unit = {},
) {
    private class Layout(
        val keys: LongArray,
        val rendered: BooleanArray,
        val index: Map<Long, Int>,
    ) {
        val count: Int get() = keys.size
    }

    private class Node(
        val m: Long,
        val f: Int,
        val l: Node? = null,
        val r: Node? = null,
    ) {
        fun update(
            lo: Int,
            hi: Int,
            idx: Int,
            dM: Long,
            dF: Int,
        ): Node {
            if (hi - lo == 1) return Node(m + dM, f + dF)
            val mid = (lo + hi) ushr 1
            val nl = if (idx < mid) l!!.update(lo, mid, idx, dM, dF) else l!!
            val nr = if (idx >= mid) r!!.update(mid, hi, idx, dM, dF) else r!!
            return Node(nl.m + nr.m, nl.f + nr.f, nl, nr)
        }
    }

    private class Geometry(
        val layout: Layout,
        val root: Node?,
        val sum: Long,
        val pos: Int,
        val heights: Map<Long, Int>,
    ) {
        val averageHeight: Double get() = if (pos == 0) 0.0 else sum.toDouble() / pos

        fun heightOf(index: Int): Double {
            if (!layout.rendered[index]) return 0.0
            val key = layout.keys[index]
            return if (key == NO_KEY) averageHeight else heights[key]?.toDouble() ?: averageHeight
        }
    }

    private val layout =
        derivedStateOf {
            val count = itemCount()
            val keys = LongArray(count) { keyAt(it) ?: NO_KEY }
            val rendered = BooleanArray(count) { isRendered(it) }
            val index = HashMap<Long, Int>(count)
            for (i in 0 until count) if (rendered[i] && keys[i] != NO_KEY) index[keys[i]] = i
            Layout(keys, rendered, index)
        }

    private val committed = mutableStateOf<Geometry?>(null)
    internal var geometryRebuilds: Int = 0
        private set

    private val geometry =
        derivedStateOf {
            val itemCount = itemCount()
            var rebuilt = false
            InteractionProfiling.measure(
                name = "prefix_sum_rebuild",
                itemCount = itemCount,
                block = {
                    val current = layout.value
                    val heights = measuredHeights.toMap()
                    val synced = committed.value
                    if (synced != null && synced.layout === current && synced.heights === heights) {
                        synced
                    } else {
                        rebuilt = true
                        computeGeometry(current, heights)
                    }
                },
                report = { _: Geometry -> rebuilt },
            )
        }

    private fun computeGeometry(
        layout: Layout,
        heights: Map<Long, Int>,
    ): Geometry {
        var sum = 0L
        var pos = 0
        for (h in heights.values) if (h > 0) sum += h.also { pos++ }

        fun build(
            lo: Int,
            hi: Int,
        ): Node {
            if (hi - lo == 1) {
                val h = if (layout.rendered[lo] && layout.keys[lo] != NO_KEY) heights[layout.keys[lo]] else null
                return Node(h?.toLong() ?: 0L, if (layout.rendered[lo] && h == null) 1 else 0)
            }
            val mid = (lo + hi) ushr 1
            val l = build(lo, mid)
            val r = build(mid, hi)
            return Node(l.m + r.m, l.f + r.f, l, r)
        }
        geometryRebuilds++
        return Geometry(layout, if (layout.count > 0) build(0, layout.count) else null, sum, pos, heights)
    }

    /** Records [height] for [serialNumber] with an O(log N) tree update instead of a rebuild. */
    fun recordHeight(
        serialNumber: Long,
        height: Int,
    ) {
        if (height <= 0) return
        val prev = measuredHeights[serialNumber]
        if (prev == height) return
        println("RECORD_HEIGHT $serialNumber $height")
        if (serialNumber == 59L) {
            Throwable("RECORD_STACK").stackTrace.take(70).forEach { println("  at $it") }
        }
        val base = geometry.value
        measuredHeights[serialNumber] = height
        committed.value = base.withHeight(serialNumber, prev, height, measuredHeights.toMap())
    }

    /** Drops cached heights for lines that have left the buffer. */
    fun removeHeightsBefore(oldestSerial: Long) {
        val keys = measuredHeights.keys.filter { it < oldestSerial }
        if (keys.isEmpty()) return
        var current = geometry.value
        for (key in keys) {
            val removed = measuredHeights.remove(key) ?: continue
            current = current.withHeight(key, removed, null, measuredHeights.toMap())
        }
        committed.value = current
    }

    private fun Geometry.withHeight(
        key: Long,
        oldH: Int?,
        newH: Int?,
        heights: Map<Long, Int>,
    ): Geometry {
        val idx = layout.index[key]
        val dM = if (idx != null) (newH ?: 0).toLong() - (oldH ?: 0).toLong() else 0L
        val dF = if (idx != null) (if (newH == null) 1 else 0) - (if (oldH == null) 1 else 0) else 0
        val nextRoot = if (idx != null && (dM != 0L || dF != 0)) root?.update(0, layout.count, idx, dM, dF) else root
        val dSum = (if (newH != null && newH > 0) newH.toLong() else 0L) - (if (oldH != null && oldH > 0) oldH.toLong() else 0L)
        val dCnt = (if (newH != null && newH > 0) 1 else 0) - (if (oldH != null && oldH > 0) 1 else 0)
        return Geometry(layout, nextRoot, sum + dSum, pos + dCnt, heights)
    }

    /** Total height of the content, summing measured heights and estimating the rest. */
    val contentSize: Double
        get() {
            val g = geometry.value
            // Content padding is read live here (cheap, and changes only on a relayout) rather than
            // inside the prefix-sum derivation, so that scrolling does not invalidate the sums. This
            // matches the stock adapter, which adds beforeContentPadding + afterContentPadding so the
            // scrollable range (contentSize - viewportSize) reaches the list's true bottom.
            val info = state.layoutInfo
            val content = g.root?.let { it.m.toDouble() + g.averageHeight * it.f } ?: 0.0
            return content + info.beforeContentPadding + info.afterContentPadding
        }

    val viewportSize: Double
        get() {
            val info = state.layoutInfo
            return (info.viewportEndOffset - info.viewportStartOffset).toDouble()
        }

    /** Distance from the top of the content to the top of the viewport. */
    val scrollOffset: Double
        get() {
            val g = geometry.value
            val end = state.firstVisibleItemIndex.coerceIn(0, g.layout.count)
            val avg = g.averageHeight

            fun query(
                n: Node?,
                lo: Int,
                hi: Int,
            ): Double {
                if (n == null || end <= lo) return 0.0
                if (end >= hi) return n.m.toDouble() + avg * n.f
                val mid = (lo + hi) ushr 1
                return query(n.l, lo, mid) + query(n.r, mid, hi)
            }
            return query(g.root, 0, g.layout.count) + state.firstVisibleItemScrollOffset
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
        val current = this.scrollOffset
        val viewport = viewportSize
        var distance = scrollOffset - current
        // At the exact viewport boundary grouped tree sums can round one ulp away from the legacy
        // left-to-right prefix sum, flipping the scrollBy/scrollToItem choice. Re-evaluate the rare
        // boundary case against the legacy sum so the sticky-scroll decision matches.
        val cutoff = 1e-9 * maxOf(1.0, viewport, abs(scrollOffset), abs(current))
        if (abs(abs(distance) - viewport) <= cutoff) {
            val legacy = legacyPrefixHeight(geometry.value, state.firstVisibleItemIndex) + state.firstVisibleItemScrollOffset
            distance = scrollOffset - legacy
        }
        if (abs(distance) <= viewport) {
            state.scrollBy(distance.toFloat())
        } else {
            // A snap is not a scroll to Compose, so leave the direction flag alone and tell the
            // follower directly: otherwise a thumb drag back past a viewport leaves it following,
            // and the next line yanks the view back to the bottom.
            if (distance < 0) onUserScrollBackward()
            snapTo(scrollOffset)
        }
    }

    private fun legacyPrefixHeight(
        g: Geometry,
        end: Int,
    ): Double {
        var total = 0.0
        for (i in 0 until end.coerceIn(0, g.layout.count)) total += g.heightOf(i)
        return total
    }

    internal fun snapTarget(scrollOffset: Double): Pair<Int, Int>? {
        val g = geometry.value
        if (g.layout.count <= 0) return null
        val target = scrollOffset.coerceAtLeast(0.0)
        var total = 0.0
        for (i in 0 until g.layout.count) {
            val before = total
            total += g.heightOf(i)
            if (total > target) return i to (target - before).toInt().coerceAtLeast(0)
        }
        return null
    }

    private suspend fun snapTo(scrollOffset: Double) {
        val count = geometry.value.layout.count
        if (count > 0) snapTarget(scrollOffset)?.let { (i, off) -> state.scrollToItem(i, off) } ?: state.scrollToItem(count - 1)
    }
}
