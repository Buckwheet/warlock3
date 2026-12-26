package warlockfe.warlock3.app

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withContext
import warlockfe.warlock3.compose.ui.window.InteractionProfiling
import warlockfe.warlock3.compose.ui.window.InteractionSample
import warlockfe.warlock3.compose.ui.window.StreamProfileSnapshot
import warlockfe.warlock3.compose.ui.window.StreamProfiling
import warlockfe.warlock3.compose.ui.window.StreamStallEvent
import warlockfe.warlock3.compose.ui.window.WindowFrameTelemetry
import warlockfe.warlock3.wrayth.network.FeedProfileSnapshot
import warlockfe.warlock3.wrayth.network.FeedProfiling
import warlockfe.warlock3.wrayth.network.FeedStallEvent
import java.io.File
import java.lang.management.ManagementFactory
import java.time.Instant
import kotlin.math.roundToLong

private const val MAX_FRAMES = 120
private const val MAX_STREAM_REPORTS = 20
private const val MAX_STALLS = 20
private const val MAX_FEED_REPORTS = 20
private const val MAX_FEED_STALLS = 20
private const val MAX_FRAME_STALLS = 50
private const val MAX_SAMPLES = 60
private const val MAX_INTERACTIONS = 200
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
    val runId: Long = 0L,
    val frameTimingEnabled: Boolean = false,
    val fps: Double = 0.0,
    val frameMaxMs: Double = 0.0,
    val streamReports: List<StreamProfileSnapshot> = emptyList(),
    val stalls: List<StreamStallEvent> = emptyList(),
    val feedReports: List<FeedProfileSnapshot> = emptyList(),
    val feedStalls: List<FeedStallEvent> = emptyList(),
    val frameStalls: List<FrameStallEvent> = emptyList(),
    val samples: List<PerformanceSample> = emptyList(),
    val interactionSamples: List<InteractionSample> = emptyList(),
    val interactionSummaries: Map<String, InteractionSummary> = emptyMap(),
)

/** Bounded recent statistics for one UI interaction name. */
internal data class InteractionSummary(
    val name: String,
    val count: Int,
    val maxMs: Double,
    val p95Ms: Double,
    val jank33: Int,
    val jank50: Int,
    val jank100: Int,
    val jank250: Int,
)

internal data class GcTotals(
    val count: Long,
    val timeMs: Long,
)

/** GC work done between two reads; a collector reporting -1 (undefined) counts as no work. */
internal fun gcDelta(
    previous: GcTotals,
    current: GcTotals,
): GcTotals = GcTotals((current.count - previous.count).coerceAtLeast(0), (current.timeMs - previous.timeMs).coerceAtLeast(0))

internal fun formatDecimal(value: Double): String = ((value * 10).roundToLong() / 10.0).toString()

/** Runs a blocking reader interruptibly so cancelling the sampling effect stops waits and probes promptly. */
private suspend fun <T> sampleOffThread(reader: () -> T?): T? = runInterruptible { runCatching { reader() }.getOrNull() }

private fun summarizeInteraction(
    name: String,
    durations: Collection<Double>,
): InteractionSummary {
    val sorted = durations.sorted()
    val p95 = ((sorted.size * 95 + 99) / 100 - 1).coerceIn(0, sorted.lastIndex)
    return InteractionSummary(
        name = name,
        count = sorted.size,
        maxMs = sorted.last(),
        p95Ms = sorted[p95],
        jank33 = durations.count { it >= 33.0 },
        jank50 = durations.count { it >= 50.0 },
        jank100 = durations.count { it >= 100.0 },
        jank250 = durations.count { it >= 250.0 },
    )
}

/** Live session telemetry for `--profile` and Help -> Performance; every mutation takes [lock] and every buffer is bounded. */
internal class PerformanceMonitor(
    initialEnabled: Boolean = false,
    // Injectable so tests can drive the interval arithmetic without waiting on a real collector.
    private val gcReader: () -> GcTotals = ::readManagementGcTotals,
    // Runs before the CSV lock is taken, so a test can hold one writer at the entry to the lock.
    private val beforeCsvLock: () -> Unit = {},
    // Runs inside the CSV lock, before the run is revalidated, so a test can park a writer there.
    private val beforeSample: () -> Unit = {},
    private val afterCsvSample: () -> Unit = {},
    private val telemetry: TelemetrySink = TelemetrySink.Off,
    private val groupMirror: () -> GroupMirrorReport? = { null },
    private val totalScrollbackLines: () -> Int? = { null },
    private val connectedTabs: () -> Int? = { null },
    // Injectable so tests can supply deterministic CPU readings without real collectors.
    private val processCpuReader: () -> Double? = ::readProcessCpuPct,
    private val threadGroupCpu: ThreadGroupCpu = ThreadGroupCpu(),
    // Injectable so tests can supply deterministic memory readings without real collectors.
    private val postGcLiveReader: () -> Double? = { null },
    private val offHeapReader: () -> Double? = { readOffHeapGapMb() },
    private val directBufferReader: () -> Double? = { readDirectBufferMb() },
    private val privateBytesReader: () -> Double? = { readPrivateBytesMb() },
    // Off-heap memory reads /proc/self/stat on Linux; keep them off the frame callback's thread.
    private val memoryDispatcher: CoroutineDispatcher = Dispatchers.IO,
) {
    private val lock = Any()
    private val frames = ArrayDeque<Long>()
    private val reports = ArrayDeque<StreamProfileSnapshot>()
    private val stallEvents = ArrayDeque<StreamStallEvent>()
    private val feedReports = ArrayDeque<FeedProfileSnapshot>()
    private val feedStallEvents = ArrayDeque<FeedStallEvent>()
    private val frameStallEvents = ArrayDeque<FrameStallEvent>()
    private val sampleHistory = ArrayDeque<PerformanceSample>()

    // Protects only the lightweight UI interaction buffer so recordInteraction never waits on [lock].
    // Lock order when both are taken: always [lock] -> [interactionLock].
    private val interactionLock = Any()
    private val pendingInteractions = ArrayDeque<InteractionSample>()
    private val interactionHistory = ArrayDeque<InteractionSample>()
    private val interactionSummaries = mutableMapOf<String, InteractionSummary>()
    private val _state = MutableStateFlow(PerformanceUiState(enabled = initialEnabled, frameTimingEnabled = initialEnabled))
    val state: StateFlow<PerformanceUiState> = _state.asStateFlow()

    // The CSV sampler owns gcBaseline; manual samples use their own interval.
    private var gcBaseline: GcTotals? = null
    private var manualGcBaseline: GcTotals? = null
    private var healthGcBaseline: GcTotals? = null
    private var interactionEnabled: Boolean = initialEnabled
    private var interactionAttached: Boolean = true
    private var telemetryClient: PostHogTelemetryClient? = null
    private var performanceTelemetryClient: PostHogTelemetryClient? = null

    // Advances on every attach/detach of performance telemetry, so a sample taken across an opt-out
    // cannot publish after consent is restored on the same client instance.
    private var performanceConsentRevision: Long = 0L
    private var healthBaselineStoreRevision: Long? = null

    init {
        StreamProfiling.enabled = initialEnabled
        FeedProfiling.enabled = initialEnabled
        synchronized(interactionLock) { syncInteractionLocked() }
        _state.value = _state.value.copy(runId = StreamProfiling.currentSession().runId)
        if (initialEnabled) manualGcBaseline = readGcTotals().also { gcBaseline = it }
        if (initialEnabled) telemetry.runStarted(_state.value.runId)
    }

    internal fun setInteractionAttached(attached: Boolean) {
        synchronized(interactionLock) {
            interactionAttached = attached
            syncInteractionLocked()
        }
    }

    internal fun setTelemetryInteraction(client: PostHogTelemetryClient?) {
        synchronized(interactionLock) {
            telemetryClient = client
            syncInteractionLocked()
        }
    }

    internal fun setPerformanceTelemetry(client: PostHogTelemetryClient?) {
        val storeRevision = client?.performanceConsentRevision()
        synchronized(lock) {
            if (client != performanceTelemetryClient) performanceConsentRevision++
            if (client == null || (performanceTelemetryClient == null && storeRevision == null)) {
                resetHealthBaselinesLocked()
            } else if (performanceTelemetryClient == null && storeRevision != null) {
                healthGcBaseline = readGcTotals()
                threadGroupCpu.reset()
                healthBaselineStoreRevision = storeRevision
            }
            performanceTelemetryClient = client
            WindowFrameTelemetry.setEnabled(client != null)
            val frameTiming = _state.value.enabled || client != null
            if (_state.value.frameTimingEnabled != frameTiming) _state.value = _state.value.copy(frameTimingEnabled = frameTiming)
        }
    }

    private fun syncInteractionLocked() {
        val m = interactionAttached
        val c = telemetryClient
        InteractionProfiling.enabled = (m && interactionEnabled) || c != null
        InteractionProfiling.onInteraction =
            when {
                m && interactionEnabled && c != null -> { s ->
                    recordInteraction(s)
                    c.recordInteraction(s.name, s.durationMs, s.itemCount)
                }

                c != null -> { s -> c.recordInteraction(s.name, s.durationMs, s.itemCount) }

                m -> ::recordInteraction

                else -> null
            }
    }

    fun setEnabled(enabled: Boolean) {
        synchronized(lock) {
            synchronized(interactionLock) {
                StreamProfiling.enabled = enabled
                FeedProfiling.enabled = enabled
                interactionEnabled = enabled
                syncInteractionLocked()
            }
            if (!enabled) _state.value = drainInteractionsLocked(_state.value)
            // Take the run from the profiler itself; every transition starts a new one, so a sampler
            // or writer left behind by the old run can no longer publish into it.
            val runId = StreamProfiling.currentSession().runId
            val current = _state.value
            val frameTiming = enabled || performanceTelemetryClient != null
            if (current.enabled != enabled) {
                if (enabled) {
                    // Baseline now, not the process's whole GC history.
                    manualGcBaseline = readGcTotals().also { gcBaseline = it }
                    telemetry.runStarted(runId)
                } else {
                    telemetry.runStopped()
                }
                _state.value = current.copy(enabled = enabled, runId = runId, frameTimingEnabled = frameTiming)
            } else if (current.runId != runId || current.frameTimingEnabled != frameTiming) {
                if (current.runId != runId) telemetry.runStarted(runId)
                _state.value = current.copy(runId = runId, frameTimingEnabled = frameTiming)
            }
        }
    }

    fun recordFrameNanos(
        deltaNanos: Long,
        runId: Long = _state.value.runId,
    ) {
        if (deltaNanos <= 0) return
        synchronized(lock) {
            val state = _state.value
            // A frame awaiting when profiling stopped or restarted belongs to neither run; check the
            // switch under this lock too, so a caller still holding its previous flag cannot collect.
            if (!state.frameTimingEnabled || runId != state.runId) return
            frames.addLast(deltaNanos)
            while (frames.size > MAX_FRAMES) frames.removeFirst()
            val average = frames.sum() / frames.size
            val maxMs = (frames.maxOrNull() ?: 0L) / 1_000_000.0
            _state.value = _state.value.copy(fps = if (average > 0) 1_000_000_000.0 / average else 0.0, frameMaxMs = maxMs)
        }
    }

    fun recordStreamReport(snapshot: StreamProfileSnapshot) {
        synchronized(lock) {
            // Only the run that emitted this report may add it; a restart replaces the identity.
            val state = _state.value
            if (!state.enabled || snapshot.runId != state.runId) return
            reports.addLast(snapshot)
            while (reports.size > MAX_STREAM_REPORTS) reports.removeFirst()
            _state.value = state.copy(streamReports = reports.toList())
            telemetry.streamReport(snapshot)
        }
    }

    fun recordStall(event: StreamStallEvent) {
        synchronized(lock) {
            val state = _state.value
            if (!state.enabled || event.runId != state.runId) return
            stallEvents.addLast(event)
            while (stallEvents.size > MAX_STALLS) stallEvents.removeFirst()
            _state.value = state.copy(stalls = stallEvents.toList())
            telemetry.streamStall(event)
        }
    }

    fun recordFeedReport(snapshot: FeedProfileSnapshot): Unit =
        synchronized(lock) {
            if (!_state.value.enabled || snapshot.runId != FeedProfiling.currentRunId()) return
            feedReports.addLast(snapshot)
            while (feedReports.size > MAX_FEED_REPORTS) feedReports.removeFirst()
            _state.value = _state.value.copy(feedReports = feedReports.toList())
            telemetry.feedReport(snapshot)
        }

    fun recordFeedStall(event: FeedStallEvent): Unit =
        synchronized(lock) {
            if (!_state.value.enabled || event.runId != FeedProfiling.currentRunId()) return
            feedStallEvents.addLast(event)
            while (feedStallEvents.size > MAX_FEED_STALLS) feedStallEvents.removeFirst()
            _state.value = _state.value.copy(feedStalls = feedStallEvents.toList())
            telemetry.feedStall(event)
        }

    fun recordFrameStall(
        event: FrameStallEvent,
        runId: Long = _state.value.runId,
    ) {
        val client =
            synchronized(lock) {
                val state = _state.value
                if (!state.frameTimingEnabled || runId != state.runId) return
                if (state.enabled) {
                    frameStallEvents.addLast(event)
                    while (frameStallEvents.size > MAX_FRAME_STALLS) frameStallEvents.removeFirst()
                    _state.value = state.copy(frameStalls = frameStallEvents.toList())
                    telemetry.frameStall(event)
                }
                performanceTelemetryClient
            }
        client?.recordUiStall(event.gapMs, event.focusedBefore, event.focusedAfter, event.stack)
    }

    /** Publishes one session health snapshot to PostHog; the client enforces the performanceMetrics opt-in. */
    suspend fun recordSessionHealth(
        windowCount: Int,
        tabCount: Int,
    ) {
        val (client, consentRevision) =
            synchronized(lock) { (performanceTelemetryClient ?: return) to performanceConsentRevision }
        val startStoreRevision = client.performanceConsentRevision()
        synchronized(lock) {
            if (performanceTelemetryClient !== client || performanceConsentRevision != consentRevision) return
            if (startStoreRevision == null) return resetHealthBaselinesLocked()
            if (healthBaselineStoreRevision != startStoreRevision) resetHealthBaselinesLocked()
        }
        val scrollbackLines = runCatching { totalScrollbackLines() }.getOrNull()
        val connectedTabCount = runCatching { connectedTabs() }.getOrNull() ?: tabCount
        // Sample deep memory off the UI dispatcher and outside [lock] (Linux /proc reads can block).
        val (postGcLiveMb, offHeapMb, directBufferMb, privateBytesMb) =
            withContext(memoryDispatcher) {
                listOf(
                    sampleOffThread(postGcLiveReader),
                    sampleOffThread(offHeapReader),
                    sampleOffThread(directBufferReader),
                    sampleOffThread(privateBytesReader),
                )
            }
        val currentStoreRevision = client.performanceConsentRevision()
        val emit =
            synchronized(lock) {
                // Return before touching baselines when a reattach already established new ones.
                if (performanceTelemetryClient !== client || performanceConsentRevision != consentRevision) return
                if (currentStoreRevision == null || currentStoreRevision != startStoreRevision) {
                    if (healthBaselineStoreRevision != currentStoreRevision) resetHealthBaselinesLocked()
                    return
                }
                val heap = ManagementFactory.getMemoryMXBean().heapMemoryUsage
                val state = _state.value
                val totals = readGcTotals()
                val delta = gcDelta(healthGcBaseline ?: totals, totals).also { healthGcBaseline = totals }
                val processCpu = runCatching { processCpuReader() }.getOrNull()
                val threadCpu = threadGroupCpu.sample()
                val threadCount = runCatching { ManagementFactory.getThreadMXBean().threadCount }.getOrNull()
                healthBaselineStoreRevision = currentStoreRevision
                {
                    client.recordSessionHealth(
                        state.fps,
                        state.frameMaxMs,
                        heap.used / MB,
                        heap.max / MB,
                        delta.timeMs,
                        windowCount,
                        tabCount,
                        processCpu,
                        threadCpu?.uiPct,
                        threadCpu?.gcPct,
                        threadCpu?.networkPct,
                        postGcLiveMb,
                        offHeapMb,
                        directBufferMb,
                        totalScrollbackLines = scrollbackLines,
                        expectedConsentRevision = startStoreRevision,
                        threadCount = threadCount,
                        privateBytesMb = privateBytesMb,
                    )
                    client.recordGcPauseSpike(
                        delta.timeMs,
                        heap.used / MB,
                        heap.max / MB,
                        connectedTabCount,
                        scrollbackLines ?: 0,
                    )
                    WindowFrameTelemetry.drain(client::recordWindowFrameMetrics)
                }
            }
        emit()
    }

    private fun resetHealthBaselinesLocked() {
        healthGcBaseline = null
        threadGroupCpu.invalidate()
        healthBaselineStoreRevision = null
    }

    /** A frame gap that was not drawing. Counted in telemetry only; it is not a stall event. */
    fun recordIdleGap(runId: Long = _state.value.runId) {
        synchronized(lock) {
            val state = _state.value
            if (!state.enabled || runId != state.runId) return
            telemetry.frameGapIdle()
        }
    }

    fun recordInteraction(sample: InteractionSample) {
        synchronized(interactionLock) {
            if (!interactionEnabled) return
            if (pendingInteractions.size >= MAX_INTERACTIONS) pendingInteractions.removeFirst()
            pendingInteractions.addLast(sample)
        }
    }

    fun flushInteractions() {
        synchronized(lock) {
            _state.value = drainInteractionsLocked(_state.value)
        }
    }

    private fun drainInteractionsLocked(state: PerformanceUiState): PerformanceUiState {
        val drained =
            synchronized(interactionLock) {
                if (pendingInteractions.isEmpty()) return state
                pendingInteractions.toList().also { pendingInteractions.clear() }
            }
        val dirtyNames = HashSet<String>()
        for (sample in drained) {
            if (interactionHistory.size >= MAX_INTERACTIONS) interactionHistory.removeFirst()
            interactionHistory.addLast(sample)
            dirtyNames.add(sample.name)
        }
        for (name in dirtyNames) {
            val durations = interactionHistory.filter { it.name == name }.map { it.durationMs }
            interactionSummaries[name] = summarizeInteraction(name, durations)
        }
        return state.copy(
            interactionSamples = interactionHistory.toList(),
            interactionSummaries = interactionSummaries.toMap(),
        )
    }

    // Only the CSV sampler advances [gcBaseline]; a manual sample advances its own interval, so it
    // neither re-reports work nor consumes the next row's interval.
    fun sample(
        windowCount: Int,
        tabCount: Int,
        connectedTabCount: Int,
        advanceGcBaseline: Boolean = false,
    ) = sampleLocked(windowCount, tabCount, connectedTabCount, advanceGcBaseline, requiredRunId = null)!!

    // Revalidates [requiredRunId] under the lock that commits the sample, closing the gap after the
    // caller's own check (a Stop or restart that lands while it waits for this lock).
    private fun sampleLocked(
        windowCount: Int,
        tabCount: Int,
        connectedTabCount: Int,
        advanceGcBaseline: Boolean,
        requiredRunId: Long?,
    ): PerformanceSample? {
        val memory = ManagementFactory.getMemoryMXBean()
        val heap = memory.heapMemoryUsage
        val nonHeap = memory.nonHeapMemoryUsage
        val threads = ManagementFactory.getThreadMXBean().threadCount
        synchronized(lock) {
            val current = _state.value
            if (requiredRunId != null && (!current.enabled || requiredRunId != current.runId)) return null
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
                    fps = current.fps,
                    frameMaxMs = current.frameMaxMs,
                )
            sampleHistory.addLast(sample)
            while (sampleHistory.size > MAX_SAMPLES) sampleHistory.removeFirst()
            _state.value = drainInteractionsLocked(current.copy(samples = sampleHistory.toList()))
            return sample
        }
    }

    fun reset() {
        synchronized(lock) {
            synchronized(interactionLock) {
                pendingInteractions.clear()
            }
            frames.clear()
            reports.clear()
            stallEvents.clear()
            feedReports.clear()
            feedStallEvents.clear()
            frameStallEvents.clear()
            sampleHistory.clear()
            interactionHistory.clear()
            interactionSummaries.clear()
            val current = _state.value
            // Reset clears local buffers only; the production GC baseline must keep accruing for session health.
            manualGcBaseline = readGcTotals().also { gcBaseline = it }
            // Keep the run identity: resetting buffers must not admit a stale sampler.
            _state.value =
                PerformanceUiState(enabled = current.enabled, runId = current.runId, frameTimingEnabled = current.frameTimingEnabled)
        }
    }

    /** Ask the telemetry sink for a manual capture; only while profiling is on. */
    fun captureDiagnostics(): Boolean = state.value.enabled && telemetry.captureDiagnostics()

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

    // Serializes header creation and row appends; a blocking append cannot be cancelled.
    private val csvLock = Any()

    // Samples and appends under [csvLock], so rows stay in the order their samples were taken even
    // when a cancelled sampler resumes after its replacement.
    fun sampleAndAppend(
        file: File,
        windowCount: Int,
        tabCount: Int,
        connectedTabCount: Int,
        runId: Long,
    ): Pair<PerformanceSample, Boolean>? {
        beforeCsvLock()
        return synchronized(csvLock) {
            // A run stopped or restarted while this writer waited must not publish into its replacement.
            if (!_state.value.enabled || _state.value.runId != runId) return@synchronized null
            beforeSample()
            // The sample revalidates [runId] under the monitor lock that commits it.
            val sample =
                sampleLocked(windowCount, tabCount, connectedTabCount, advanceGcBaseline = true, requiredRunId = runId)
                    ?: return@synchronized null
            afterCsvSample()
            // Admission is the point of no return, taken under the same lock as the run transition:
            // a Stop that committed first rejects this row, while a row admitted first may finish.
            if (!admitWrite(runId)) return@synchronized null
            telemetry.sample(sample)
            sample to runCatching { writeCsv(file, sample) }.isSuccess
        }
    }

    // Atomic with [setEnabled]'s transition, so Stop cannot land between admitting a row and
    // starting its append.
    private fun admitWrite(runId: Long): Boolean =
        synchronized(lock) {
            val state = _state.value
            state.enabled && state.runId == runId
        }

    private fun writeCsv(
        file: File,
        sample: PerformanceSample,
    ) {
        // A fresh install can have no user-data directory at all yet.
        file.parentFile?.mkdirs()
        if (!file.exists()) file.writeText("$csvHeader\n")
        file.appendText("${toCsvRow(sample)}\n")
    }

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
                        " exec max=${formatDecimal(it.maxExecMs)} depth=${it.peakDepth}" +
                        " flush ${it.flushCount} avg=${formatDecimal(it.avgFlushMs)}ms max=${formatDecimal(it.maxFlushMs)}ms" +
                        " | ${it.topOps}",
                )
            }
            appendLine("Stalls (${state.stalls.size}):")
            state.stalls.takeLast(5).forEach {
                val (metric, unit) = if (it.label == "flushAll") "flush" to "streams" else "waited" to "depth"
                appendLine("  ${it.timestamp} [${it.tag}] '${it.label}' $metric=${formatDecimal(it.waitedMs)}ms $unit=${it.queueDepth}")
            }
            appendLine("Feed / Parse reports (${state.feedReports.size}) / stalls (${state.feedStalls.size}):")
            state.feedReports.takeLast(5).forEach {
                appendLine(
                    "  [${it.tag}] ${it.lines} lines / ${it.chars} chars / ${it.events} events in ${it.windowMs}ms" +
                        " parse avg=${formatDecimal(it.avgParseUs)}us max=${formatDecimal(it.maxParseMs)}ms" +
                        " dispatch avg=${formatDecimal(it.avgDispatchUs)}us max=${formatDecimal(it.maxDispatchMs)}ms",
                )
            }
            state.feedStalls.takeLast(5).forEach {
                appendLine("  ${it.timestamp} [${it.tag}] ${it.stage} ${formatDecimal(it.durationMs)}ms ${it.detail}")
            }
            appendLine("Frame stalls (${state.frameStalls.size}):")
            state.frameStalls.takeLast(5).forEach {
                appendLine("  gap=${formatDecimal(it.gapMs)}ms focus=${it.focusedBefore}->${it.focusedAfter}")
                appendLine("    [${it.stackThreadName ?: "frame"}] ${it.stack.take(3).joinToString(" < ").ifEmpty { "no stack" }}")
                appendLine("    [${it.mainStackThreadName ?: "main"}] ${it.mainStack.take(3).joinToString(" < ").ifEmpty { "no stack" }}")
            }
            appendLine("Group mirror:")
            val mirror = groupMirror()?.takeIf { it.stat != null }
            if (mirror == null) {
                appendLine("  no data yet")
            } else {
                val s = mirror.stat!!
                appendLine(
                    "  leaderPresent=${s.leaderPresent} liveSiblings=${s.liveSiblings} mirrorWindows=${s.mirrorWindows} trackedSiblings=${s.trackedSiblings}",
                )
                appendLine("  mirrorRecompositions=${mirror.recompositions} (last interval)")
                appendLine("  panelUpdates=${mirror.panelUpdates.values.sum()} ${mirror.panelUpdates}")
            }
        }
    }

    private fun readGcTotals(): GcTotals = gcReader()
}

private fun readManagementGcTotals(): GcTotals {
    val beans = ManagementFactory.getGarbageCollectorMXBeans()
    return GcTotals(beans.sumOf { it.collectionCount.coerceAtLeast(0) }, beans.sumOf { it.collectionTime.coerceAtLeast(0) })
}
