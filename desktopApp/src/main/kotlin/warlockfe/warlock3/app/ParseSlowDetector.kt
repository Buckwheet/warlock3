package warlockfe.warlock3.app

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

internal class ParseSlowDetector : Detector {
    override val code = "PARSE_SLOW"

    override fun judge(input: DetectorInput): Verdict? {
        val parse = (input.metrics["feed.parseMaxMs"] as? JsonObject).number("p95")
        val dispatch = (input.metrics["feed.dispatchMaxMs"] as? JsonObject).number("p95")
        if (parse == null && dispatch == null) return null
        val limit = AlertThresholds.PARSE_SLOW_P95_MS
        return Verdict(
            bad = (parse ?: 0.0) > limit || (dispatch ?: 0.0) > limit,
            severity = AlertSeverity.WARN,
            evidence =
                buildJsonObject {
                    put("parseP95Ms", parse.toTelemetryJson())
                    put("dispatchP95Ms", dispatch.toTelemetryJson())
                    put("limitMs", limit)
                },
            suggestion = "check feed.parseMaxMs and stream.execMaxMs; capture a thread dump on the parse thread (issue #16 P4)",
        )
    }
}
