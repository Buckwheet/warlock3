package warlockfe.warlock3.app

import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

internal class HeapNearMaxDetector : Detector {
    override val code = "HEAP_NEAR_MAX"

    override fun judge(input: DetectorInput): Verdict? {
        val live = input.metrics.number("heap.postGcLiveMb") ?: return null
        val max = input.body.number("heapMaxMb")?.takeIf { it > 0 } ?: return null
        val fraction = live / max
        val severity = if (fraction > AlertThresholds.HEAP_CRITICAL_FRACTION) AlertSeverity.CRITICAL else AlertSeverity.WARN
        return Verdict(
            bad = fraction >= AlertThresholds.HEAP_NEAR_MAX_FRACTION,
            severity = severity,
            evidence =
                buildJsonObject {
                    put("postGcLiveMb", live)
                    put("heapMaxMb", max)
                    put("fraction", fraction)
                },
            suggestion = "capture a class histogram and a thread dump (diagnostics, issue #16 P4)",
        )
    }
}
