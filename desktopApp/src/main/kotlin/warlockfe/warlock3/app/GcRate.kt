package warlockfe.warlock3.app

import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.lang.management.ManagementFactory

/** Each read is one interval, measured from the previous read. The first read has no baseline and is null. */
internal class GcRate(
    private val now: () -> Long = System::nanoTime,
    private val gcTotals: () -> GcTotals = ::readGcTotalsLocal,
    private val allocatedBytes: () -> Long?,
) {
    private var last: Triple<Long, GcTotals, Long?>? = null

    @Synchronized
    fun read(): JsonElement {
        val t = now()
        val gc = gcTotals()
        val alloc = allocatedBytes()
        val prev = last
        last = Triple(t, gc, alloc)
        if (prev == null) {
            return buildJsonObject {
                put("percentOfInterval", JsonNull)
                put("allocMbPerSec", JsonNull)
            }
        }
        val seconds = (t - prev.first) / 1e9
        if (seconds <= 0) {
            return buildJsonObject {
                put("percentOfInterval", JsonNull)
                put("allocMbPerSec", JsonNull)
            }
        }
        val gcPercent = ((gc.timeMs - prev.second.timeMs).coerceAtLeast(0) / (seconds * 1000)) * 100.0
        val allocMb = alloc?.let { current -> prev.third?.let { p -> (current - p).coerceAtLeast(0) / (1024.0 * 1024.0) / seconds } }
        return buildJsonObject {
            put("percentOfInterval", JsonPrimitive(gcPercent))
            put("allocMbPerSec", allocMb?.let { JsonPrimitive(it) } ?: JsonNull)
        }
    }
}

private fun readGcTotalsLocal(): GcTotals {
    val beans = ManagementFactory.getGarbageCollectorMXBeans()
    return GcTotals(beans.sumOf { it.collectionCount.coerceAtLeast(0) }, beans.sumOf { it.collectionTime.coerceAtLeast(0) })
}

private fun readAllocatedBytesLocal(): Long? {
    val bean = ManagementFactory.getThreadMXBean() as? com.sun.management.ThreadMXBean ?: return null
    if (!bean.isThreadAllocatedMemorySupported) return null
    return bean.allThreadIds.sumOf { bean.getThreadAllocatedBytes(it) }.coerceAtLeast(0)
}

internal fun registerGcRate(
    registry: MetricRegistry,
    rate: GcRate = GcRate(allocatedBytes = ::readAllocatedBytesLocal),
) {
    registry.jsonGauge("gc.rate") { rate.read() }
}
