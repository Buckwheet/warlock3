package warlockfe.warlock3.app

import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

internal class UiFrozenDetector : Detector {
    override val code = "UI_FROZEN"
    private var overBudget = 0

    override fun judge(input: DetectorInput): Verdict? {
        val lag = input.metrics.number("uiLagMs")
        val frame = input.body.number("frameMaxMs")
        if (lag == null && frame == null) return null
        if (frame != null) overBudget = if (frame >= AlertThresholds.FRAME_BUDGET_MS) overBudget + 1 else 0
        val lagBad = lag != null && lag > AlertThresholds.UI_LAG_MS
        val frameBad = overBudget >= AlertThresholds.SUSTAINED_INTERVALS
        return Verdict(
            bad = lagBad || frameBad,
            severity = if (lagBad) AlertSeverity.CRITICAL else AlertSeverity.WARN,
            evidence =
                buildJsonObject {
                    put("uiLagMs", lag.toTelemetryJson())
                    put("frameMaxMs", frame.toTelemetryJson())
                    put("framesOverBudgetIntervals", overBudget)
                },
            suggestion = "capture a thread dump, then check the UI thread in it (issue #16 P4)",
        )
    }

    override fun reset() {
        overBudget = 0
    }
}
