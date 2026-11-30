package warlockfe.warlock3.app

import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

internal class TelemetryDegradedDetector : Detector {
    override val code = "TELEMETRY_DEGRADED"
    private var lastDropped: Double? = null
    private var lastErrors: Double? = null

    override fun judge(input: DetectorInput): Verdict? {
        val dropped = input.counters.number("telemetryDropped")
        val errors = input.counters.number("telemetryErrors")
        if (dropped == null || errors == null) return null
        val overheadMs = input.counters.number("telemetryOverheadMs") ?: 0.0

        val prevDropped = lastDropped
        val prevErrors = lastErrors
        lastDropped = dropped
        lastErrors = errors

        val droppedDelta = if (prevDropped == null) 0.0 else dropped - prevDropped
        val errorDelta = if (prevErrors == null) 0.0 else errors - prevErrors
        val budgetMs = AlertThresholds.TELEMETRY_OVERHEAD_FRACTION * input.intervalMs
        val bad = droppedDelta > 0 || errorDelta > 0 || overheadMs > budgetMs

        return Verdict(
            bad = bad,
            severity = AlertSeverity.WARN,
            evidence =
                buildJsonObject {
                    put("droppedDelta", droppedDelta)
                    put("errorDelta", errorDelta)
                    put("overheadMs", overheadMs)
                    put("budgetMs", budgetMs)
                },
            suggestion = "check telemetry writer health: queue depth, writer errors, disk latency",
        )
    }

    override fun reset() {
        lastDropped = null
        lastErrors = null
    }
}
