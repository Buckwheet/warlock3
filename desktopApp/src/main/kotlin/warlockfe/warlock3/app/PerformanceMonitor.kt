package warlockfe.warlock3.app

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import warlockfe.warlock3.compose.ui.window.StreamProfileSnapshot
import warlockfe.warlock3.compose.ui.window.StreamProfiling
import warlockfe.warlock3.compose.ui.window.StreamStallEvent
import java.io.File
import java.lang.management.ManagementFactory
import java.time.Instant
import kotlin.math.roundToLong

private const val MAX_FRAMES = 120
private const val MAX_STREAM_REPORTS = 20
private const val MAX_STALLS = 20
private const val MAX_SAMPLES = 60
private const val MB = 1024L * 1024L

/** One JVM/session measurement; also the row written to the perf CSV. */
internal data class PerformanceSample(
    val timestamp: String,
    val windowCount: Int,
    val tabCount: Int,
    val connectedTabCount: Int,
    val heapUsedMb: Long,
    val heapCommittedMb: Long,
    val heapMaxMb: Long,
    val nonHeapUsedMb: Long,
    val threads: Int,
    val gcCount: Long,
    val gcDeltaCount: Long,
    val gcDeltaTimeMs: Long,
    val fps: Double,
    val frameMaxMs: Double,
)

/** What [PerformanceMonitor] publishes; every list is bounded in the monitor. */
internal data class PerformanceUiState(
    val enabled: Boolean = false,
    val fps: Double = 0.0,
    val frameMaxMs: Double = 0.0,
    val streamReports: List<StreamProfileSnapshot> = emptyList(),
    val stalls: List<StreamStallEvent> = emptyList(),
    val samples: List<PerformanceSample> = emptyList(),
)

internal data class GcTotals(
    val count: Long,
    val timeMs: Long,
)

/** GC work done between two reads; a collector reporting -1 (undefined) counts as no work. */
internal fun gcDelta(
    previous: GcTotals,
    current: GcTotals,
): GcTotals =
    GcTotals(
        (current.count - previous.count).coerceAtLeast(0),
        (current.timeMs - previous.timeMs).coerceAtLeast(0),
    )

internal fun formatDecimal(value: Double): String = ((value * 10).roundToLong() / 10.0).toString()

/**
 * Live session telemetry for `--profile` and Help -> Performance. Frames arrive on the UI thread and
 * stream reports on each connection's consumer coroutine, so every mutation takes [lock]; every
 * buffer is bounded, so days of running cost no more memory than the first minute.
 */
internal class PerformanceMonitor(
    initialEnabled: Boolean = false,
    // Injectable so tests can drive the interval arithmetic without waiting on a real collector.
    private val gcReader: () -> GcTotals = ::readManagementGcTotals,
) {
    private val lock = Any()
    private val frames = ArrayDeque<Long>()
    private val reports = ArrayDeque<StreamProfileSnapshot>()
    private val stallEvents = ArrayDeque<StreamStallEvent>()
    private val sampleHistory = ArrayDeque<PerformanceSample>()
    private val _state = MutableStateFlow(PerformanceUiState(enabled = initialEnabled))
    val state: StateFlow<PerformanceUiState> = _state.asStateFlow()

    // Two independent intervals: the periodic CSV sampler owns gcBaseline, while each manual sample
    // measures from (and advances) manualGcBaseline, so clicking Sample now repeatedly neither
    // re-reports the same GC work nor consumes the CSV row's interval.
    private var gcBaseline: GcTotals? = null
    private var manualGcBaseline: GcTotals? = null

    init {
        StreamProfiling.enabled = initialEnabled
        if (initialEnabled) gcBaseline = readGcTotals()
    }

    fun setEnabled(enabled: Boolean) {
        synchronized(lock) {
            StreamProfiling.enabled = enabled
            if (enabled) {
                // Baseline now, not the process's whole GC history.
                val totals = readGcTotals()
                gcBaseline = totals
                manualGcBaseline = totals
            }
            _state.value = _state.value.copy(enabled = enabled)
        }
    }

    fun recordFrameNanos(deltaNanos: Long) {
        if (deltaNanos <= 0) return
        synchronized(lock) {
            frames.addLast(deltaNanos)
            while (frames.size > MAX_FRAMES) frames.removeFirst()
            val average = frames.sum() / frames.size
            _state.value =
                _state.value.copy(
                    fps = if (average > 0) 1_000_000_000.0 / average else 0.0,
                    frameMaxMs = (frames.maxOrNull() ?: 0L) / 1_000_000.0,
                )
        }
    }

    fun recordStreamReport(snapshot: StreamProfileSnapshot) {
        synchronized(lock) {
            reports.addLast(snapshot)
            while (reports.size > MAX_STREAM_REPORTS) reports.removeFirst()
            _state.value = _state.value.copy(streamReports = reports.toList())
        }
    }

    fun recordStall(event: StreamStallEvent) {
        synchronized(lock) {
            stallEvents.addLast(event)
            while (stallEvents.size > MAX_STALLS) stallEvents.removeFirst()
            _state.value = _state.value.copy(stalls = stallEvents.toList())
        }
    }

    /**
     * Takes one measurement. [advanceGcBaseline] is true only for the periodic CSV sampler, which
     * owns the CSV interval; a manual sample measures and advances its own interval, so it neither
     * re-reports work nor consumes the interval the next CSV row is measured against.
     */
    fun sample(
        windowCount: Int,
        tabCount: Int,
        connectedTabCount: Int,
        advanceGcBaseline: Boolean = false,
    ): PerformanceSample {
        val memory = ManagementFactory.getMemoryMXBean()
        val heap = memory.heapMemoryUsage
        val nonHeap = memory.nonHeapMemoryUsage
        val threads = ManagementFactory.getThreadMXBean().threadCount
        synchronized(lock) {
            val totals = readGcTotals()
            // An unset baseline means the interval starts here: no work has accrued yet.
            val delta = gcDelta((if (advanceGcBaseline) gcBaseline else manualGcBaseline) ?: totals, totals)
            if (advanceGcBaseline) gcBaseline = totals else manualGcBaseline = totals
            val sample =
                PerformanceSample(
                    timestamp = Instant.now().toString(),
                    windowCount = windowCount,
                    tabCount = tabCount,
                    connectedTabCount = connectedTabCount,
                    heapUsedMb = heap.used / MB,
                    heapCommittedMb = heap.committed / MB,
                    heapMaxMb = heap.max / MB,
                    nonHeapUsedMb = nonHeap.used / MB,
                    threads = threads,
                    gcCount = totals.count,
                    gcDeltaCount = delta.count,
                    gcDeltaTimeMs = delta.timeMs,
                    fps = _state.value.fps,
                    frameMaxMs = _state.value.frameMaxMs,
                )
            sampleHistory.addLast(sample)
            while (sampleHistory.size > MAX_SAMPLES) sampleHistory.removeFirst()
            _state.value = _state.value.copy(samples = sampleHistory.toList())
            return sample
        }
    }

    fun reset() {
        synchronized(lock) {
            frames.clear()
            reports.clear()
            stallEvents.clear()
            sampleHistory.clear()
            val totals = readGcTotals()
            gcBaseline = totals
            manualGcBaseline = totals
            _state.value = PerformanceUiState(enabled = _state.value.enabled)
        }
    }

    fun formatSummary(sample: PerformanceSample): String =
        "heap=${sample.heapUsedMb}/${sample.heapCommittedMb}/${sample.heapMaxMb}MB nonHeap=${sample.nonHeapUsedMb}MB" +
            " gc=${sample.gcCount} (+${sample.gcDeltaCount}/${sample.gcDeltaTimeMs}ms) threads=${sample.threads}" +
            " windows=${sample.windowCount} tabs=${sample.tabCount} connected=${sample.connectedTabCount}" +
            " fps=${formatDecimal(sample.fps)} maxFrame=${formatDecimal(sample.frameMaxMs)}ms"

    val csvHeader: String =
        "timestamp,windows,tabs,connected,heapUsedMb,heapCommittedMb,heapMaxMb,nonHeapUsedMb," +
            "threads,gcCount,gcDeltaCount,gcDeltaTimeMs,fps,frameMaxMs"

    fun toCsvRow(sample: PerformanceSample): String =
        listOf(
            sample.timestamp,
            sample.windowCount,
            sample.tabCount,
            sample.connectedTabCount,
            sample.heapUsedMb,
            sample.heapCommittedMb,
            sample.heapMaxMb,
            sample.nonHeapUsedMb,
            sample.threads,
            sample.gcCount,
            sample.gcDeltaCount,
            sample.gcDeltaTimeMs,
            formatDecimal(sample.fps),
            formatDecimal(sample.frameMaxMs),
        ).joinToString(",")

    // Serializes header creation and row appends. Cancelling the periodic sampler cannot cancel a
    // blocking append already in progress, so a restarted sampler must wait for it rather than race
    // it and potentially truncate the file with a second header write.
    private val csvLock = Any()

    /** Appends [sample] to [file], writing the header first when the file is new. */
    fun appendCsv(
        file: File,
        sample: PerformanceSample,
    ): Boolean =
        runCatching {
            // A fresh install can have no user-data directory at all yet.
            file.parentFile?.mkdirs()
            synchronized(csvLock) {
                if (!file.exists()) file.writeText("$csvHeader\n")
                file.appendText("${toCsvRow(sample)}\n")
            }
        }.isSuccess

    fun formatReport(): String {
        val state = _state.value
        val latest = state.samples.lastOrNull()
        return buildString {
            appendLine("Warlock performance report")
            appendLine("Profiling: ${if (state.enabled) "enabled" else "disabled"}")
            appendLine("Frames: fps=${formatDecimal(state.fps)} maxFrame=${formatDecimal(state.frameMaxMs)}ms")
            appendLine(latest?.let { "Latest: ${formatSummary(it)}" } ?: "Latest: no samples yet")
            if (latest != null) {
                appendLine(
                    "Peak: heap=${state.samples.maxOf { it.heapUsedMb }}MB nonHeap=${state.samples.maxOf { it.nonHeapUsedMb }}MB" +
                        " threads=${state.samples.maxOf { it.threads }} gcPause=${state.samples.maxOf { it.gcDeltaTimeMs }}ms",
                )
            }
            appendLine("Stream reports (${state.streamReports.size}):")
            state.streamReports.takeLast(5).forEach {
                appendLine(
                    "  [${it.tag}] ${it.ops} ops in ${it.windowMs}ms wait max=${formatDecimal(it.maxWaitMs)}" +
                        " exec max=${formatDecimal(it.maxExecMs)} depth=${it.peakDepth} | ${it.topOps}",
                )
            }
            appendLine("Stalls (${state.stalls.size}):")
            state.stalls.takeLast(5).forEach {
                appendLine("  ${it.timestamp} [${it.tag}] '${it.label}' waited=${formatDecimal(it.waitedMs)}ms depth=${it.queueDepth}")
            }
        }
    }

    private fun readGcTotals(): GcTotals = gcReader()
}

private fun readManagementGcTotals(): GcTotals =
    GcTotals(
        ManagementFactory.getGarbageCollectorMXBeans().sumOf { it.collectionCount.coerceAtLeast(0) },
        ManagementFactory.getGarbageCollectorMXBeans().sumOf { it.collectionTime.coerceAtLeast(0) },
    )
