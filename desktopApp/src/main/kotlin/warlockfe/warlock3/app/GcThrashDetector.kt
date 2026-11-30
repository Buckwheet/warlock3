package warlockfe.warlock3.app

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

internal class GcThrashDetector : Detector {
    override val code = "GC_THRASH"

    override fun judge(input: DetectorInput): Verdict? {
        val percent = (input.metrics["gc.rate"] as? JsonObject).number("percentOfInterval") ?: return null
        return Verdict(
            bad = percent > AlertThresholds.GC_THRASH_PERCENT,
            severity = AlertSeverity.WARN,
            evidence =
                buildJsonObject {
                    put("percentOfInterval", percent)
                    put("thresholdPercent", AlertThresholds.GC_THRASH_PERCENT)
                },
            suggestion = "check gc.pauseMs and gc.rate, then the allocation sources in a class histogram (issue #16 P4)",
        )
    }
}
