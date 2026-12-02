package warlockfe.warlock3.app

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * Judges growth of one value series by its least-squares fit over time. Null until GROWTH_MIN_POINTS points.
 *
 * [onlyOnChange] exists because some gauges (e.g. post-GC live set) change only at GC, not every sample:
 * in that case a point is recorded only when the value differs from the previous one.
 */
internal open class GrowthDetector(
    override val code: String,
    private val suggestion: String,
    private val unit: String,
    private val minPerHour: Double,
    private val onlyOnChange: Boolean,
    private val minRise: Double? = null,
    private val minSpanMs: Long? = null,
    capacity: Int = AlertThresholds.GROWTH_WINDOW,
    private val read: (DetectorInput) -> Double?,
) : Detector {
    private val window = TrendWindow(capacity)
    private var last: Double? = null

    override fun judge(input: DetectorInput): Verdict? {
        val value = read(input) ?: return null
        if (!onlyOnChange || value != last) window.add(input.tsEpochMs.toDouble(), value)
        last = value
        if (window.size < AlertThresholds.GROWTH_MIN_POINTS) return null
        val fit = window.fit() ?: return null
        val perHour = fit.slope * MS_PER_HOUR
        val rise = (window.last() ?: 0.0) - (window.first() ?: 0.0)
        val bad =
            fit.rSquared >= AlertThresholds.GROWTH_MIN_R2 &&
                perHour >= minPerHour &&
                (minRise == null || rise >= minRise) &&
                (minSpanMs == null || window.spanMs() >= minSpanMs.toDouble())
        return Verdict(bad, AlertSeverity.WARN, evidence(fit, perHour), suggestion)
    }

    private fun evidence(
        fit: Fit,
        perHour: Double,
    ): JsonObject =
        buildJsonObject {
            put("unit", unit)
            put("slopePerHour", perHour)
            put("rSquared", fit.rSquared)
            put("window", window.size)
            put("first", window.first())
            put("last", window.last())
        }

    override fun reset() {
        window.clear()
        last = null
    }
}

internal fun leakSuspectDetector(): Detector =
    GrowthDetector(
        code = "LEAK_SUSPECT",
        suggestion = "capture a class histogram (diagnostics, issue #16 P4)",
        unit = "mb",
        minPerHour = AlertThresholds.LEAK_MIN_MB_PER_HOUR,
        onlyOnChange = true,
        minRise = AlertThresholds.LEAK_MIN_RISE_MB,
        minSpanMs = AlertThresholds.GROWTH_MIN_SPAN_MS,
        capacity = AlertThresholds.LEAK_WINDOW_SAMPLES,
    ) { input -> input.metrics.number("heap.postGcLiveMb") }

internal fun offHeapGrowthDetector(): Detector =
    GrowthDetector(
        code = "OFFHEAP_GROWTH",
        suggestion = "compare process.committedMb with heap and non-heap; check buffers.* and threads.byGroup",
        unit = "mb",
        minPerHour = AlertThresholds.OFFHEAP_MIN_MB_PER_HOUR,
        onlyOnChange = false,
    ) { input -> input.metrics.number("process.offHeapGapMb") }

internal fun handlesGrowingDetector(): Detector =
    GrowthDetector(
        code = "HANDLES_GROWING",
        suggestion = "compare process.openHandles with threads.byGroup and buffers.*; capture a thread dump",
        unit = "count",
        minPerHour = AlertThresholds.HANDLES_MIN_PER_HOUR,
        onlyOnChange = false,
    ) { input -> input.metrics.number("process.openHandles") }
