package warlockfe.warlock3.app

internal class AlertEngine(
    private val detectors: List<Detector>,
) {
    private var gates = detectors.associateWith { AlertGate() }
    private val active = LinkedHashMap<Detector, TelemetryAlert>()

    /** Writer thread only. Returns the events to write, in detector order. */
    fun onSample(input: DetectorInput): List<TelemetryAlert> {
        val out = ArrayList<TelemetryAlert>()
        for (d in detectors) {
            val verdict = runCatching { d.judge(input) }.getOrNull() ?: continue
            when (gates.getValue(d).update(verdict.bad)) {
                Transition.RAISED -> {
                    val alert = TelemetryAlert(d.code, verdict.severity, AlertState.RAISED, verdict.evidence, verdict.suggestion)
                    active[d] = alert
                    out += alert
                }

                Transition.CLEARED -> {
                    val prev = active.remove(d) ?: continue
                    out += TelemetryAlert(d.code, prev.severity, AlertState.CLEARED, verdict.evidence, prev.suggestion)
                }

                null -> {
                    Unit
                }
            }
        }
        return out
    }

    fun activeAlerts(): List<TelemetryAlert> = active.values.toList()

    fun reset() {
        gates = detectors.associateWith { AlertGate() }
        active.clear()
        detectors.forEach { it.reset() }
    }
}
