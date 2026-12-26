package warlockfe.warlock3.app

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.io.File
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

private class ScopedThreadCpuSource(
    private val delegate: ThreadCpuSource,
    private val namespace: Long,
) : ThreadCpuSource {
    override fun threadIds(): LongArray = delegate.threadIds().map { it + namespace }.toLongArray()

    override fun cpuNanos(id: Long): Long = delegate.cpuNanos(id - namespace)

    override fun name(id: Long): String? = delegate.name(id - namespace)
}

private const val ID_NAMESPACE_SHIFT = 56

private class CompositeThreadCpuSource(
    sources: List<ThreadCpuSource>,
) : ThreadCpuSource {
    private val scoped = sources.mapIndexed { index, source -> ScopedThreadCpuSource(source, index.toLong() shl ID_NAMESPACE_SHIFT) }

    private fun owner(id: Long): ScopedThreadCpuSource? = scoped.getOrNull((id ushr ID_NAMESPACE_SHIFT).toInt())

    override fun threadIds(): LongArray = scoped.flatMap { it.threadIds().asIterable() }.toLongArray()

    override fun cpuNanos(id: Long): Long = owner(id)?.cpuNanos(id) ?: -1L

    override fun name(id: Long): String? = owner(id)?.name(id)
}

/**
 * Merges sources whose thread ids live in separate namespaces (JVM thread ids are positive, OS tids
 * overlap them), so a CPU delta never compares two unrelated threads.
 */
internal fun combinedThreadCpuSource(vararg sources: ThreadCpuSource?): ThreadCpuSource? {
    val present = sources.filterNotNull()
    return when (present.size) {
        0 -> null
        1 -> present.single()
        else -> CompositeThreadCpuSource(present)
    }
}

// Linux /proc/self/task/<tid>/stat reports utime+stime in user-space clock ticks, fixed at 100 Hz
// for /proc on every supported Linux architecture (USER_HZ).
private const val PROC_CLOCK_TICKS_PER_SECOND = 100.0

private class ProcTaskThreadCpuSource(
    private val taskDir: File,
    private val clockTicksPerSecond: Double,
) : ThreadCpuSource {
    override fun threadIds(): LongArray =
        runCatching {
            taskDir.listFiles()?.mapNotNull { it.name.toLongOrNull() }?.toLongArray() ?: LongArray(0)
        }.getOrDefault(LongArray(0))

    override fun cpuNanos(id: Long): Long =
        runCatching {
            val stat = File(File(taskDir, id.toString()), "stat").readText()
            val close = stat.lastIndexOf(')')
            if (close < 0) return@runCatching -1L
            val fields = stat.substring(close + 1).trim().split(Regex("\\s+"))
            if (fields.size <= 12) return@runCatching -1L
            val utime = fields[11].toLongOrNull() ?: return@runCatching -1L
            val stime = fields[12].toLongOrNull() ?: return@runCatching -1L
            ((utime + stime) * 1_000_000_000.0 / clockTicksPerSecond).toLong()
        }.getOrDefault(-1L)

    override fun name(id: Long): String? =
        runCatching {
            val dir = File(taskDir, id.toString())
            val comm = File(dir, "comm")
            val fromComm = if (comm.isFile) comm.readText().trim() else ""
            if (fromComm.isNotEmpty()) {
                fromComm
            } else {
                val stat = File(dir, "stat").readText()
                val open = stat.indexOf('(')
                val close = stat.lastIndexOf(')')
                if (open >= 0 && close > open) stat.substring(open + 1, close) else null
            }
        }.getOrNull()
}

/**
 * HotSpot's GC workers are NonJavaThreads, so [java.lang.management.ThreadMXBean] cannot see them.
 * On Linux their per-thread CPU is in /proc/self/task; elsewhere no supported JDK API exposes it,
 * so the source is null and the GC field stays absent.
 */
internal fun linuxGcThreadCpuSource(
    taskDir: File = File("/proc/self/task"),
    clockTicksPerSecond: Double = PROC_CLOCK_TICKS_PER_SECOND,
): ThreadCpuSource? {
    if (!taskDir.isDirectory || !taskDir.canRead()) return null
    val native = ProcTaskThreadCpuSource(taskDir, clockTicksPerSecond)
    return object : ThreadCpuSource {
        override fun threadIds(): LongArray =
            native.threadIds().filter { threadCpuGroupOf(native.name(it)) == ThreadCpuGroup.GC }.toLongArray()

        override fun cpuNanos(id: Long): Long = native.cpuNanos(id)

        override fun name(id: Long): String? = native.name(id)
    }
}

internal fun defaultThreadCpuSource(): ThreadCpuSource? =
    runCatching {
        combinedThreadCpuSource(
            runCatching { jdkThreadCpuSource() }.getOrNull(),
            runCatching { linuxGcThreadCpuSource() }.getOrNull(),
        )
    }.getOrNull()

internal enum class ThreadCpuGroup { UI, GC, NETWORK }

// First matching pattern wins. GC includes HotSpot's GC/G1/Gang workers and the VM thread.
// Network counts only a pool whose thread name identifies it as network-only (the JDK HttpClient);
// the shared coroutine pool also runs frame-stall, mirror and feed work, so its CPU is not
// attributable to network and the group is omitted.
internal fun threadCpuGroupOf(name: String?): ThreadCpuGroup? {
    val n = name ?: return null
    return when {
        n == "main" || n.startsWith("AWT-") || n.startsWith("Skiko") -> ThreadCpuGroup.UI

        n == "VM Thread" || n.startsWith("GC") || n.startsWith("G1 ") ||
            n.startsWith("Gang worker") || n.startsWith("ZGC") || n.startsWith("ZWorker") ||
            n.startsWith("Shenandoah") -> ThreadCpuGroup.GC

        n.startsWith("HttpClient-") -> ThreadCpuGroup.NETWORK

        else -> null
    }
}

/** Percent of one core spent by each group between two calls; a group with no thread in both intervals is null. */
internal data class ThreadGroupCpuPct(
    val uiPct: Double?,
    val gcPct: Double?,
    val networkPct: Double?,
)

internal class ThreadGroupCpu(
    private val sourceProvider: () -> ThreadCpuSource? = { defaultThreadCpuSource() },
    private val groupOf: (String?) -> ThreadCpuGroup? = ::threadCpuGroupOf,
    private val now: () -> Long = System::nanoTime,
) {
    private var lastCpu: Map<Long, Long> = emptyMap()
    private var lastNanos: Long? = null
    private val resolvedSource: ThreadCpuSource? by lazy(LazyThreadSafetyMode.NONE) { runCatching { sourceProvider() }.getOrNull() }

    /** Drops the interval baseline without reading thread CPU, for when collection is disabled. */
    @Synchronized
    fun invalidate() {
        lastCpu = emptyMap()
        lastNanos = null
    }

    /** Restarts the interval at the current thread CPU totals, as when telemetry first turns on. */
    @Synchronized
    fun reset() {
        // Drop the old baseline first so a failed prime cannot report CPU activity from before the reset.
        lastCpu = emptyMap()
        lastNanos = null
        try {
            resolvedSource?.let(::prime)
        } catch (_: Throwable) {
        }
    }

    @Synchronized
    fun sample(): ThreadGroupCpuPct? =
        runCatching {
            val src = resolvedSource ?: return@runCatching null
            if (lastNanos == null) return@runCatching prime(src).let { null }
            sampleLocked(src)
        }.getOrNull()

    private fun prime(src: ThreadCpuSource) {
        val currentNanos = now()
        val next = HashMap<Long, Long>()
        for (id in src.threadIds()) src.cpuNanos(id).takeIf { it >= 0 }?.let { next[id] = it }
        lastCpu = next
        lastNanos = currentNanos
    }

    private fun sampleLocked(src: ThreadCpuSource): ThreadGroupCpuPct? {
        val previousNanos = lastNanos ?: return null
        val currentNanos = now()
        val elapsedNanos = currentNanos - previousNanos
        if (elapsedNanos <= 0L) return null
        val nextCpu = HashMap<Long, Long>()
        val deltas = HashMap<ThreadCpuGroup, Long>()
        val groups = HashSet<ThreadCpuGroup>()
        for (id in src.threadIds()) {
            val cpu = src.cpuNanos(id)
            if (cpu < 0) continue
            nextCpu[id] = cpu
            val group = groupOf(src.name(id)) ?: continue
            val previous = lastCpu[id] ?: continue
            groups += group
            deltas[group] = (deltas[group] ?: 0L) + (cpu - previous).coerceAtLeast(0L)
        }
        lastCpu = nextCpu
        lastNanos = currentNanos

        fun pct(group: ThreadCpuGroup): Double? = if (group in groups) (deltas[group] ?: 0L) / elapsedNanos.toDouble() * 100.0 else null
        return ThreadGroupCpuPct(pct(ThreadCpuGroup.UI), pct(ThreadCpuGroup.GC), pct(ThreadCpuGroup.NETWORK))
    }
}

internal fun registerTopThreadCpu(
    registry: MetricRegistry,
    source: ThreadCpuSource? = defaultThreadCpuSource(),
) {
    registry.declareCapability("threadCpu", source != null)
    val top = source?.let { TopThreadCpu(it) }
    registry.jsonGauge("threads.topCpu") { top?.sample() }
}
