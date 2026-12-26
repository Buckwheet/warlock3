package warlockfe.warlock3.app

import java.io.File
import java.lang.management.ManagementFactory
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

private const val MB_BYTES = 1024.0 * 1024.0
private val LINUX_MEM = Regex("""^(RssAnon|VmData):\s*([0-9]+(?:\.[0-9]+)?)\s*((?i:B|KB|MB|GB))\s*$""", RegexOption.MULTILINE)
private val MACOS_MEM = Regex("""\b(phys_footprint|Footprint):\s*([0-9]+(?:\.[0-9]+)?)\s*(B|KB|MB|GB)\b""")
private val UNIT_TO_MB = mapOf("B" to 1.0 / MB_BYTES, "KB" to 1.0 / 1024.0, "MB" to 1.0, "GB" to 1024.0)

/** Process committed virtual memory in bytes, or null. Meaning differs per OS; see docs (P6). */
internal fun readProcessCommittedBytes(): Long? =
    (ManagementFactory.getOperatingSystemMXBean() as? com.sun.management.OperatingSystemMXBean)?.committedVirtualMemorySize?.takeIf {
        it >=
            0
    }

private fun parsePreferredMb(
    text: String,
    regex: Regex,
    preferredKey: String,
): Double? {
    var fallback: Double? = null
    for (match in regex.findAll(text)) {
        val factor = UNIT_TO_MB[match.groupValues[3].uppercase()] ?: continue
        val mb = (match.groupValues[2].toDoubleOrNull()?.times(factor))?.takeIf { it.isFinite() && it >= 0.0 } ?: continue
        if (match.groupValues[1] == preferredKey) return mb
        fallback = mb
    }
    return fallback
}

/** Private memory in MB from a Linux /proc/<pid>/status body: anonymous RSS, else the data segment. */
internal fun parseLinuxPrivateBytesMb(status: String): Double? = parsePreferredMb(status, LINUX_MEM, "RssAnon")

/** Private memory in MB from macOS `footprint -p` output: phys_footprint, else the header Footprint line. */
internal fun parseMacosPrivateBytesMb(output: String): Double? = parsePreferredMb(output, MACOS_MEM, "phys_footprint")

/** Raw `footprint -p <pid>` output, or null on timeout, interruption or a failed launch. */
internal fun readMacosFootprintOutput(
    launch: () -> Process = {
        ProcessBuilder("/usr/bin/footprint", "-p", ProcessHandle.current().pid().toString()).redirectErrorStream(true).start()
    },
    startReader: (Runnable) -> Thread = { task -> thread(isDaemon = true, name = "macos-footprint-reader") { task.run() } },
): String? {
    val process = runCatching { launch() }.getOrNull() ?: return null
    var reader: Thread? = null
    return try {
        val read = FutureTask { process.inputStream.bufferedReader().use { it.readText() } }
        reader = startReader(read)
        if (!process.waitFor(5, TimeUnit.SECONDS)) return null
        read.get(5, TimeUnit.SECONDS).takeIf { process.exitValue() == 0 }
    } catch (_: Throwable) {
        null
    } finally {
        process.destroyForcibly()
        awaitCleanup { process.waitFor(it, TimeUnit.NANOSECONDS) }
        listOf(process.inputStream, process.outputStream, process.errorStream).forEach { runCatching { it.close() }.let {} }
        reader?.let { t -> awaitCleanup { t.join(TimeUnit.NANOSECONDS.toMillis(it).coerceAtLeast(1)) } }
    }
}

private inline fun awaitCleanup(await: (Long) -> Unit) {
    val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2)
    while (true) {
        val remainingNs = deadline - System.nanoTime()
        if (remainingNs <= 0) return
        try {
            return await(remainingNs)
        } catch (_: InterruptedException) {
        }
    }
}

/** Process private memory in MB across Windows, Linux, and macOS, or null when unavailable. */
internal fun readPrivateBytesMb(
    osName: String = System.getProperty("os.name").orEmpty(),
    linuxStatus: () -> String? = { runCatching { File("/proc/self/status").readText() }.getOrNull() },
    windowsCommittedBytes: () -> Long? = ::readProcessCommittedBytes,
    macosFootprint: () -> String? = ::readMacosFootprintOutput,
): Double? =
    runCatching {
        when (osName.substringBefore(' ').lowercase()) {
            "windows" -> windowsCommittedBytes()?.takeIf { it >= 0 }?.let { it / MB_BYTES }
            "linux" -> linuxStatus()?.let(::parseLinuxPrivateBytesMb)
            "mac", "darwin" -> macosFootprint()?.let(::parseMacosPrivateBytesMb)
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
