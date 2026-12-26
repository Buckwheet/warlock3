package warlockfe.warlock3.app

import java.io.File
import java.lang.management.ManagementFactory
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

private const val MB_BYTES = 1024.0 * 1024.0
private const val FOOTPRINT_TIMEOUT_SECONDS = 5L
private const val FOOTPRINT_CLEANUP_SECONDS = 2L
private val STATUS_FIELD_SPLIT = Regex("\\s+")
private val MACOS_FOOTPRINT = Regex("""\b(phys_footprint|Footprint):\s*([0-9]+(?:\.[0-9]+)?)\s*(B|KB|MB|GB|TB)\b""")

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

/** Private memory in MB from macOS `footprint -p` output: phys_footprint, else the header Footprint line. */
internal fun parseMacosPrivateBytesMb(output: String): Double? {
    var header: Double? = null
    for (match in MACOS_FOOTPRINT.findAll(output)) {
        val amount = match.groupValues[2].toDoubleOrNull() ?: continue
        val mb =
            when (match.groupValues[3].uppercase()) {
                "B" -> amount / MB_BYTES
                "KB" -> amount / 1024.0
                "MB" -> amount
                "GB" -> amount * 1024.0
                else -> amount * 1024.0 * 1024.0
            }
        if (!mb.isFinite() || mb < 0.0) continue
        if (match.groupValues[1] == "phys_footprint") return mb
        header = mb
    }
    return header
}

/** Raw `footprint -p <pid>` output, or null on timeout, interruption or a failed launch. */
internal fun readMacosFootprintOutput(
    launch: () -> Process = {
        ProcessBuilder("/usr/bin/footprint", "-p", ProcessHandle.current().pid().toString()).redirectErrorStream(true).start()
    },
): String? {
    val process = runCatching { launch() }.getOrNull() ?: return null
    val read = FutureTask { process.inputStream.bufferedReader().use { it.readText() } }
    val reader = thread(isDaemon = true, name = "macos-footprint-reader") { read.run() }
    return try {
        if (!process.waitFor(FOOTPRINT_TIMEOUT_SECONDS, TimeUnit.SECONDS)) return null
        read.get(FOOTPRINT_TIMEOUT_SECONDS, TimeUnit.SECONDS).takeIf { process.exitValue() == 0 }
    } catch (_: InterruptedException) {
        null
    } catch (_: Exception) {
        null
    } finally {
        cleanupFootprint(process, reader)
    }
}

/** Kills the probe, closes its pipes and awaits both the process and its reader before returning. */
private fun cleanupFootprint(
    process: Process,
    reader: Thread,
) {
    process.destroyForcibly()
    awaitCleanup { remainingNs -> process.waitFor(remainingNs, TimeUnit.NANOSECONDS) }
    for (stream in listOf(process.inputStream, process.outputStream, process.errorStream)) {
        try {
            stream.close()
        } catch (_: Exception) {
        }
    }
    awaitCleanup { remainingNs -> reader.join(TimeUnit.NANOSECONDS.toMillis(remainingNs).coerceAtLeast(1)) }
}

/** Runs a blocking cleanup wait, retrying with the remaining budget if cancellation interrupts it. */
private inline fun awaitCleanup(await: (Long) -> Unit) {
    val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(FOOTPRINT_CLEANUP_SECONDS)
    while (true) {
        val remainingNs = deadline - System.nanoTime()
        if (remainingNs <= 0) return
        try {
            await(remainingNs)
            return
        } catch (_: InterruptedException) {
            // Cancellation interrupts the probe; cleanup must still finish before the probe returns.
        }
    }
}

/**
 * Process private memory in MB: Windows private commit, Linux anonymous RSS/data, macOS phys_footprint;
 * null when the platform has no reader or the read fails.
 */
internal fun readPrivateBytesMb(
    osName: String = System.getProperty("os.name").orEmpty(),
    linuxStatus: () -> String? = { runCatching { File("/proc/self/status").readText() }.getOrNull() },
    windowsCommittedBytes: () -> Long? = ::readProcessCommittedBytes,
    macosFootprint: () -> String? = ::readMacosFootprintOutput,
): Double? =
    runCatching {
        when {
            osName.startsWith("Windows", ignoreCase = true) -> {
                windowsCommittedBytes()?.takeIf { it >= 0 }?.let { it / MB_BYTES }
            }

            osName.startsWith("Linux", ignoreCase = true) -> {
                linuxStatus()?.let(::parseLinuxPrivateBytesMb)
            }

            osName.startsWith("Mac", ignoreCase = true) || osName.equals("Darwin", ignoreCase = true) -> {
                macosFootprint()?.let(::parseMacosPrivateBytesMb)
            }

            else -> {
                null
            }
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
