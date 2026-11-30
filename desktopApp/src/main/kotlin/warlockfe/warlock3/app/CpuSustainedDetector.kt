package warlockfe.warlock3.app

import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

internal class CpuSustainedDetector : Detector {
    override val code = "CPU_SUSTAINED"
    private var run = 0

    override fun judge(input: DetectorInput): Verdict? {
        val load = input.metrics.number("process.cpuLoad") ?: return null
        run = if (load > AlertThresholds.CPU_SUSTAINED_LOAD) run + 1 else 0
        return Verdict(
            bad = run >= AlertThresholds.SUSTAINED_INTERVALS,
            severity = AlertSeverity.WARN,
            evidence =
                buildJsonObject {
                    put("cpuLoad", load)
                    put("intervals", run)
                    put("topThreads", input.metrics["threads.topCpu"] ?: JsonNull)
                },
            suggestion = "capture diagnostics: thread dump with CPU per thread (issue #16 P4)",
        )
    }

    override fun reset() {
        run = 0
    }
}
