package warlockfe.warlock3.compose.ui.window

import kotlin.concurrent.Volatile

/** Live stream diagnostics hooks; disabled until the desktop app opts in. */
object StreamDiagnostics {
    const val PARSE_SPIKE_THRESHOLD_MS = 25.0
    const val QUEUE_BACKLOG_THRESHOLD = 100

    @Volatile var enabled = false

    @Volatile var onStreamParseSpike: ((Double, Int, Int) -> Unit)? = null

    @Volatile var onStreamQueueBacklog: ((Int) -> Unit)? = null

    @Suppress("ktlint:standard:function-signature")
    fun recordParseSpike(durationMs: Double, highlightRuleCount: Int, alterationRuleCount: Int) {
        if (enabled && durationMs.isFinite() && durationMs >= PARSE_SPIKE_THRESHOLD_MS) {
            runCatching { onStreamParseSpike?.invoke(durationMs, highlightRuleCount, alterationRuleCount) }
        }
    }

    fun recordQueueBacklog(maxQueueDepth: Int) {
        if (enabled && maxQueueDepth > QUEUE_BACKLOG_THRESHOLD) runCatching { onStreamQueueBacklog?.invoke(maxQueueDepth) }
    }
}
