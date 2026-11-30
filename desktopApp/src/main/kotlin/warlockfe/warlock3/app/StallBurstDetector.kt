package warlockfe.warlock3.app

import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

internal class StallBurstDetector : Detector {
    override val code = "STALL_BURST"
    private var lastTotal: Double? = null

    override fun judge(input: DetectorInput): Verdict? {
        val s = input.metrics.number("stream.stalls") ?: return null
        val f = input.metrics.number("feed.stalls") ?: return null
        val total = s + f
        val last = lastTotal
        lastTotal = total
        if (last == null) return null
        val delta = total - last
        return Verdict(
            bad = delta > AlertThresholds.STALL_BURST_PER_INTERVAL,
            severity = AlertSeverity.WARN,
            evidence =
                buildJsonObject {
                    put("streamStalls", s)
                    put("feedStalls", f)
                    put("intervalDelta", delta)
                    put("limit", AlertThresholds.STALL_BURST_PER_INTERVAL)
                },
            suggestion = "check stream and feed stalls, then the sources of stalls (issue #16 P4)",
        )
    }

    override fun reset() {
        lastTotal = null
    }
}
