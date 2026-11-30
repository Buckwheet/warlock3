package warlockfe.warlock3.app

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import java.lang.management.ManagementFactory

/** First matching prefix wins. PROPOSED table; confirm against a live dump (not verified here). */
internal val THREAD_GROUP_PREFIXES =
    listOf(
        "telemetry-" to "telemetry",
        "DefaultDispatcher-worker" to "coroutine",
        "AWT-" to "awt",
        "Skiko" to "skiko",
    )

internal fun threadGroupOf(name: String): String = THREAD_GROUP_PREFIXES.firstOrNull { name.startsWith(it.first) }?.second ?: "other"

internal fun liveThreadNames(): List<String> = ManagementFactory.getThreadMXBean().dumpAllThreads(false, false).map { it.threadName }

internal fun registerThreadGroups(
    registry: MetricRegistry,
    names: () -> List<String> = ::liveThreadNames,
) {
    registry.gauge("threads.total") { names().size.toDouble() }
    registry.jsonGauge("threads.byGroup") {
        JsonObject(names().groupingBy { threadGroupOf(it) }.eachCount().mapValues { JsonPrimitive(it.value) })
    }
}
