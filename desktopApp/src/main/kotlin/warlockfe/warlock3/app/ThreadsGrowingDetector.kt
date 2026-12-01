package warlockfe.warlock3.app

import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/** One window per group. Null while no group has enough points; the fastest qualifying group is named in the evidence. */
internal class ThreadsGrowingDetector(
    private val minRise: Double = AlertThresholds.THREADS_MIN_RISE,
    private val minSpanMs: Long = AlertThresholds.THREADS_MIN_SPAN_MS,
) : Detector {
    override val code = "THREADS_GROWING"
    private val windows = HashMap<String, TrendWindow>()

    override fun judge(input: DetectorInput): Verdict? {
        val byGroup = input.metrics["threads.byGroup"] as? JsonObject ?: return null
        var judged = false
        var worst: Pair<String, Fit>? = null
        var worstWindow = 0
        for ((group, _) in byGroup) {
            val count = byGroup.number(group) ?: continue
            val window = windows.getOrPut(group) { TrendWindow(AlertThresholds.THREADS_WINDOW_SAMPLES) }
            window.add(input.tsEpochMs.toDouble(), count)
            if (window.size < AlertThresholds.GROWTH_MIN_POINTS) continue
            val fit = window.fit() ?: continue
            judged = true
            val rise = (window.last() ?: 0.0) - (window.first() ?: 0.0)
            if (fit.rSquared >= AlertThresholds.GROWTH_MIN_R2 &&
                fit.slope * MS_PER_HOUR >= AlertThresholds.THREADS_MIN_PER_HOUR &&
                rise >= minRise &&
                window.spanMs() >= minSpanMs.toDouble()
            ) {
                if (worst == null || fit.slope > worst.second.slope) {
                    worst = group to fit
                    worstWindow = window.size
                }
            }
        }
        if (!judged) return null
        val perHour = worst?.second?.slope?.let { it * MS_PER_HOUR }
        val evidence =
            buildJsonObject {
                if (worst != null) {
                    put("group", worst.first)
                    put("slopePerHour", perHour!!)
                    put("rSquared", worst.second.rSquared)
                    put("window", worstWindow)
                } else {
                    put("group", JsonNull)
                    put("slopePerHour", JsonNull)
                    put("rSquared", JsonNull)
                    put("window", 0)
                }
            }
        return Verdict(
            bad = worst != null,
            AlertSeverity.WARN,
            evidence,
            "capture a thread dump; compare threads.byGroup with process.openHandles",
        )
    }

    override fun reset() {
        windows.values.forEach { it.clear() }
        windows.clear()
    }
}
