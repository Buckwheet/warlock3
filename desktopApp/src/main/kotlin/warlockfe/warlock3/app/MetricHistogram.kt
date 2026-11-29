package warlockfe.warlock3.app

internal const val HISTOGRAM_BUCKETS = 24 // upper bounds 0.01 ms * 2^i, i in 0 until 24
internal const val HISTOGRAM_BASE_MS = 0.01

internal data class HistogramSummary(
    val count: Long,
    val min: Double?,
    val p50: Double?,
    val p95: Double?,
    val p99: Double?,
    val max: Double?,
)

/** Index of the first bucket whose bound holds [valueMs]; HISTOGRAM_BUCKETS is the overflow bucket. */
internal fun bucketOf(valueMs: Double): Int {
    var i = 0
    var bound = HISTOGRAM_BASE_MS
    while (i < HISTOGRAM_BUCKETS && valueMs > bound) {
        bound *= 2
        i++
    }
    return i
}

/** Percentiles are bucket upper bounds clamped to the interval max. Values are recorded without allocation. */
internal class MetricHistogram {
    private val counts = LongArray(HISTOGRAM_BUCKETS + 1)
    private var count = 0L
    private var min = Double.POSITIVE_INFINITY
    private var max = 0.0

    /** NaN, negative and infinite values are ignored. */
    @Synchronized
    fun record(valueMs: Double) {
        if (!(valueMs >= 0.0) || valueMs.isInfinite()) return
        counts[bucketOf(valueMs)]++
        count++
        if (valueMs < min) min = valueMs
        if (valueMs > max) max = valueMs
    }

    /** Returns the interval and resets it. An empty interval has count 0 and null everything else. */
    @Synchronized
    fun drain(): HistogramSummary {
        val summary =
            if (count == 0L) {
                HistogramSummary(0, null, null, null, null, null)
            } else {
                HistogramSummary(count, min, percentile(0.50), percentile(0.95), percentile(0.99), max)
            }
        counts.fill(0L)
        count = 0L
        min = Double.POSITIVE_INFINITY
        max = 0.0
        return summary
    }

    // Caller holds the monitor.
    private fun percentile(p: Double): Double {
        val rank =
            kotlin.math
                .ceil(p * count)
                .toLong()
                .coerceAtLeast(1)
        var seen = 0L
        for (i in counts.indices) {
            seen += counts[i]
            if (seen >= rank) return if (i == HISTOGRAM_BUCKETS) max else minOf(HISTOGRAM_BASE_MS * (1L shl i), max)
        }
        return max
    }
}
