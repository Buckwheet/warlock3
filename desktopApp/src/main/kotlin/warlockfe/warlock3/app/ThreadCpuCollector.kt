package warlockfe.warlock3.app

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.lang.management.ManagementFactory

internal interface ThreadCpuSource {
    fun threadIds(): LongArray

    fun cpuNanos(id: Long): Long // -1 for a dead thread

    fun name(id: Long): String?
}

/** Each call is one interval: the delta is against the previous call. The first call's baseline is 0 (process start). */
internal class TopThreadCpu(
    private val source: ThreadCpuSource,
    private val top: Int = 5,
) {
    private val previous = HashMap<Long, Long>()

    fun sample(): JsonArray {
        val deltas = ArrayList<Pair<Long, Long>>() // id to delta ns
        for (id in source.threadIds()) {
            val now = source.cpuNanos(id)
            if (now < 0) continue
            deltas += id to (now - (previous[id] ?: 0L)).coerceAtLeast(0L)
            previous[id] = now
        }
        return JsonArray(
            deltas.sortedByDescending { it.second }.take(top).map { (id, d) ->
                buildJsonObject {
                    put("name", source.name(id) ?: "unknown")
                    put("cpuMs", d / 1_000_000.0)
                }
            },
        )
    }
}

internal fun jdkThreadCpuSource(): ThreadCpuSource? {
    val bean = ManagementFactory.getThreadMXBean()
    if (!bean.isThreadCpuTimeSupported) return null
    return object : ThreadCpuSource {
        override fun threadIds(): LongArray = bean.allThreadIds

        override fun cpuNanos(id: Long): Long = bean.getThreadCpuTime(id)

        override fun name(id: Long): String? = bean.getThreadInfo(id)?.threadName
    }
}

internal fun registerTopThreadCpu(
    registry: MetricRegistry,
    source: ThreadCpuSource? = jdkThreadCpuSource(),
) {
    registry.declareCapability("threadCpu", source != null)
    val top = source?.let { TopThreadCpu(it) }
    registry.jsonGauge("threads.topCpu") { top?.sample() }
}
