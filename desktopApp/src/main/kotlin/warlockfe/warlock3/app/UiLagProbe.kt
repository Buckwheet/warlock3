package warlockfe.warlock3.app

internal class UiLagProbe(
    registry: MetricRegistry,
    private val now: () -> Long = System::nanoTime,
) {
    private val hist = registry.histogram("uiLagHistMs")

    @Volatile private var lastMs: Double? = null

    init {
        registry.declareCapability("uiLag", true)
        registry.gauge("uiLagMs") { lastMs }
    }

    fun started(): Long = now()

    /** Runs on the UI dispatcher. */
    fun ranOnUi(startedNanos: Long) {
        val lag = (now() - startedNanos) / 1_000_000.0
        lastMs = lag
        hist.record(lag)
    }
}
