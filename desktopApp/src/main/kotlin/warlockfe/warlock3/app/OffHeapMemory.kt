package warlockfe.warlock3.app

import java.io.File
import java.lang.management.ManagementFactory

private const val MB_BYTES = 1024.0 * 1024.0
private val STATUS_FIELD_SPLIT = Regex("\\s+")

/** Process committed virtual memory in bytes, or null. Meaning differs per OS; see docs (P6). */
internal fun readProcessCommittedBytes(): Long? =
    (ManagementFactory.getOperatingSystemMXBean() as? com.sun.management.OperatingSystemMXBean)?.committedVirtualMemorySize?.takeIf {
        it >=
            0
    }

/** Private memory in MB from a Linux /proc/<pid>/status body: anonymous RSS, else the data segment. */
internal fun parseLinuxPrivateBytesMb(status: String): Double? {
    val fields = HashMap<String, String>()
    for (line in status.lineSequence()) {
        val colon = line.indexOf(':')
        if (colon > 0) fields[line.substring(0, colon).trim()] = line.substring(colon + 1).trim()
    }
    return parseStatusKb(fields["RssAnon"]) ?: parseStatusKb(fields["VmData"])
}

private fun parseStatusKb(raw: String?): Double? {
    if (raw == null) return null
    val parts = raw.split(STATUS_FIELD_SPLIT)
    val amount = parts.getOrNull(0)?.toDoubleOrNull() ?: return null
    val kb =
        when (parts.getOrNull(1)?.lowercase()) {
            "kb" -> amount
            "mb" -> amount * 1024.0
            "b" -> amount / 1024.0
            else -> return null
        }
    val mb = kb / 1024.0
    return mb.takeIf { it.isFinite() && it >= 0.0 }
}

/**
 * Process private memory in MB: Windows private commit (the JDK's committed virtual memory is
 * GetProcessMemoryInfo's PrivateUsage there), Linux anonymous RSS/data; null elsewhere or when unreadable.
 */
internal fun readPrivateBytesMb(
    osName: String = System.getProperty("os.name").orEmpty(),
    linuxStatus: () -> String? = { runCatching { File("/proc/self/status").readText() }.getOrNull() },
    windowsCommittedBytes: () -> Long? = ::readProcessCommittedBytes,
): Double? =
    runCatching {
        when {
            osName.startsWith("Windows", ignoreCase = true) -> windowsCommittedBytes()?.takeIf { it >= 0 }?.let { it / MB_BYTES }
            osName.startsWith("Linux", ignoreCase = true) -> linuxStatus()?.let(::parseLinuxPrivateBytesMb)
            else -> null
        }
    }.getOrNull()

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
