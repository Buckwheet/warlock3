package warlockfe.warlock3.compose.ui.window

import kotlin.concurrent.Volatile

/** Optional live hooks for stream diagnostics telemetry; disabled until the desktop app opts in. */
object StreamDiagnostics {
    // Keep in step with PostHogTelemetryClient's event thresholds.
    const val PARSE_SPIKE_THRESHOLD_MS = 25.0
    const val QUEUE_BACKLOG_THRESHOLD = 100

    @Volatile
    var enabled: Boolean = false

    @Volatile
    var onStreamParseSpike: ((durationMs: Double, highlightRuleCount: Int, alterationRuleCount: Int) -> Unit)? = null

    @Volatile
    var onStreamQueueBacklog: ((maxQueueDepth: Int) -> Unit)? = null

    // True while queue depth has to be observed, so StreamWorkQueue keeps its fast path otherwise.
    val queueBacklogActive: Boolean
        get() = enabled && onStreamQueueBacklog != null

    fun recordStreamParseSpike(
        durationMs: Double,
        highlightRuleCount: Int,
        alterationRuleCount: Int,
    ) {
        if (!enabled || !durationMs.isFinite() || durationMs < PARSE_SPIKE_THRESHOLD_MS) return
        val callback = onStreamParseSpike ?: return
        runCatching { callback(durationMs, highlightRuleCount, alterationRuleCount) }
    }

    fun recordStreamQueueBacklog(maxQueueDepth: Int) {
        if (!enabled || maxQueueDepth <= QUEUE_BACKLOG_THRESHOLD) return
        val callback = onStreamQueueBacklog ?: return
        runCatching { callback(maxQueueDepth) }
    }
}
