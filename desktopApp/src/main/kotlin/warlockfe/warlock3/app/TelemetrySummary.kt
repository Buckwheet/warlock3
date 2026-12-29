package warlockfe.warlock3.app

import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.DoubleAdder
import java.util.concurrent.atomic.LongAdder

/**
 * Fixed-size counters for interaction measurements (#270). For each name it keeps count, sum,
 * largest value and counts in fixed ranges; it keeps no single values, so its size never grows.
 * [record] runs while drawing, up to hundreds of times a second and from several threads: it takes
 * no lock the upload holds and allocates nothing after the first measurement of a name.
 */
internal class TelemetrySummary {
    // The fixed ranges: below 1 ms, then 1, 2, 4, 8, 16, 33, 50, 100, 250, 1000 ms and above.
    private val bucketEndsMs = doubleArrayOf(1.0, 2.0, 4.0, 8.0, 16.0, 33.0, 50.0, 100.0, 250.0, 1000.0, Double.POSITIVE_INFINITY)

    internal class Entry(
        private val bucketEndsMs: DoubleArray,
    ) {
        val count = LongAdder()
        val totalMs = DoubleAdder()
        private val maxMsBits = AtomicLong(0)
        private val maxItems = AtomicLong(0)
        val buckets = Array(bucketEndsMs.size) { LongAdder() }

        fun record(
            durationMs: Double,
            itemCount: Int,
        ) {
            if (!durationMs.isFinite() || durationMs < 0.0) return
            count.increment()
            totalMs.add(durationMs)
            // Durations are never negative, so IEEE-754 bits order like the values themselves.
            val bits = durationMs.toRawBits()
            while (true) {
                val current = maxMsBits.get()
                if (bits <= current || maxMsBits.compareAndSet(current, bits)) break
            }
            val items = itemCount.toLong()
            while (true) {
                val current = maxItems.get()
                if (items <= current || maxItems.compareAndSet(current, items)) break
            }
            buckets[bucketOf(durationMs)].increment()
        }

        fun maxMs(): Double = java.lang.Double.longBitsToDouble(maxMsBits.get())

        fun itemsMax(): Long = maxItems.get()

        private fun bucketOf(durationMs: Double): Int {
            for (i in bucketEndsMs.indices) {
                if (durationMs < bucketEndsMs[i]) return i
            }
            return bucketEndsMs.lastIndex
        }
    }

    private val entries = ConcurrentHashMap<String, Entry>()

    fun record(
        name: String,
        durationMs: Double,
        itemCount: Int,
    ) {
        entries.computeIfAbsent(name) { Entry(bucketEndsMs) }.record(durationMs, itemCount)
    }

    /**
     * One row per name, sorted by name. Values recorded between the snapshot and the clear may be
     * counted twice or lost; that is acceptable for telemetry and keeps [record] lock-free.
     */
    fun snapshotAndClear(): List<Row> =
        entries.entries
            .sortedBy { it.key }
            .map { (name, e) ->
                val count = e.count.sum()
                val total = e.totalMs.sum()
                // p95 is the upper end of the fixed range holding the 95th percentile; the top range
                // has no end, so it reports the measured max instead.
                val target = (count * 95 + 99) / 100
                var seen = 0L
                var p95 = e.maxMs()
                for (i in e.buckets.indices) {
                    seen += e.buckets[i].sum()
                    if (seen >= target) {
                        p95 = if (bucketEndsMs[i].isFinite()) bucketEndsMs[i] else e.maxMs()
                        break
                    }
                }
                Row(name, count, if (count > 0) total / count else 0.0, p95, e.maxMs(), e.itemsMax())
            }.also { entries.clear() }

    fun clear() {
        entries.clear()
    }

    val isEmpty: Boolean get() = entries.isEmpty()

    internal data class Row(
        val name: String,
        val count: Long,
        val avgMs: Double,
        val p95Ms: Double,
        val maxMs: Double,
        val itemsMax: Long,
    )
}
