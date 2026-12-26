package warlockfe.warlock3.app

import java.lang.management.ManagementFactory

private const val MB_BYTES = 1024.0 * 1024.0

/** Process committed virtual memory in bytes, or null. Meaning differs per OS; see docs (P6). */
internal fun readProcessCommittedBytes(): Long? =
    (ManagementFactory.getOperatingSystemMXBean() as? com.sun.management.OperatingSystemMXBean)?.committedVirtualMemorySize?.takeIf {
        it >=
            0
    }

/** Heap committed and non-heap committed, in bytes. */
internal fun readHeapAndNonHeapCommittedBytes(): Pair<Long, Long> {
    val memory = ManagementFactory.getMemoryMXBean()
    return memory.heapMemoryUsage.committed to memory.nonHeapMemoryUsage.committed
}

/** Off-heap gap in MB (process committed minus heap and non-heap committed), or null when unavailable. */
internal fun readOffHeapGapMb(
    processCommitted: () -> Long? = ::readProcessCommittedBytes,
    committedPools: () -> Pair<Long, Long> = ::readHeapAndNonHeapCommittedBytes,
): Double? = processCommitted()?.let { p -> committedPools().let { (heap, nonHeap) -> (p - heap - nonHeap) / MB_BYTES } }

internal fun registerOffHeap(
    registry: MetricRegistry,
    processCommitted: () -> Long? = ::readProcessCommittedBytes,
    supported: Boolean = ManagementFactory.getOperatingSystemMXBean() is com.sun.management.OperatingSystemMXBean,
    committedPools: () -> Pair<Long, Long> = ::readHeapAndNonHeapCommittedBytes,
) {
    registry.declareCapability("processMemory", supported)
    registry.gauge("process.committedMb") { processCommitted()?.let { it / MB_BYTES } }
    registry.gauge("process.offHeapGapMb") { readOffHeapGapMb(processCommitted, committedPools) }
}
