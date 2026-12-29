package warlockfe.warlock3.app

import dev.nucleusframework.core.runtime.NucleusApp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonObjectBuilder
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import warlockfe.warlock3.compose.crash.TELEMETRY_APP_NAME
import warlockfe.warlock3.compose.crash.TELEMETRY_SCHEMA
import warlockfe.warlock3.compose.crash.telemetryChannel
import warlockfe.warlock3.compose.ui.window.InteractionProfiling
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.RandomAccessFile
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Duration
import java.time.LocalDate
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.atomic.AtomicLong
import java.util.zip.GZIPOutputStream
import kotlin.concurrent.thread
import kotlin.coroutines.resume

internal const val POSTHOG_HOST = "https://us.i.posthog.com"
internal const val POSTHOG_API_KEY = "phc_snMgoDEM3dEDGLNwVw3yACAxjq5kNBcTr5SUSJXGWGS9"
internal const val POSTHOG_BUG_REPORT_EVENT = "bug_report"

internal fun anonymizeWindowKind(rawName: String?): String =
    when (rawName) {
        "main", "story" -> "main"
        "thoughts", "room", "group_hud", "panel" -> rawName
        else -> "other"
    }

internal fun scrollbackDepthBucket(totalLines: Int): String =
    when {
        totalLines < 1000 -> "<1k"
        totalLines < 5000 -> "1k-5k"
        totalLines < 20000 -> "5k-20k"
        else -> "20k+"
    }

private const val GC_PAUSE_SPIKE_THRESHOLD_MS = 100L
private const val STREAM_PARSE_SPIKE_THRESHOLD_MS = 25.0
private const val STREAM_QUEUE_BACKLOG_THRESHOLD = 100

// #268: no mistake in this code can use up the shared PostHog allowance.
internal const val TELEMETRY_LAUNCH_LIMIT = 50
internal const val TELEMETRY_DAY_LIMIT = 200

// Slots of the launch limit kept for events that say how the session went, so noise cannot push them out.
internal const val TELEMETRY_RESERVED_SLOTS = 10

// #270: one interaction_summary per hour instead of one event per measurement.
internal const val INTERACTION_SUMMARY_INTERVAL_MS = 3_600_000L

// #271: window frame metrics leave as one app-wide event per 15 minutes, not per window.
internal const val WINDOW_METRICS_INTERVAL_MS = 15 * 60_000L

// #271: at most this many ui_stall events in a launch, one per different top frame.
internal const val MAX_UI_STALLS_PER_LAUNCH = 5

internal val TELEMETRY_RESERVED_EVENTS =
    setOf("app_session_start", "app_session_end", "connection_outcome", "updater_outcome", "app_startup")

/**
 * Counts what one computer sends in one day as a date and a number in a small file beside the
 * telemetry preferences; nothing here identifies anyone. Two app processes share the file, each
 * read-and-increment under an exclusive file lock. An unreadable or unwritable file is not an
 * error: the launch limit alone then counts, per #268.
 */
internal class TelemetryDailyQuota(
    private val file: File,
    private val today: () -> String = { LocalDate.now().toString() },
) {
    // File locks are held per JVM, so two clients in one process serialise here first and the
    // file lock only mediates between separate app processes.
    private fun tryAcquireLocked(): Boolean =
        runCatching {
            file.parentFile?.mkdirs()
            RandomAccessFile(file, "rw").use { raf ->
                raf.channel.lock().use {
                    val text = raf.length().let { len -> ByteArray(len.toInt()).also { raf.readFully(it) }.decodeToString() }
                    val parts = text.trim().split(' ')
                    val count = if (parts.size == 2 && parts[0] == today() && parts[1].toLongOrNull() != null) parts[1].toLong() else 0L
                    if (count >= TELEMETRY_DAY_LIMIT) return false
                    raf.setLength(0)
                    raf.write("${today()} ${count + 1}".toByteArray(Charsets.UTF_8))
                }
            }
            true
        }.getOrDefault(true)

    fun tryAcquire(): Boolean = synchronized(inProcessLock) { tryAcquireLocked() }

    private companion object {
        private val inProcessLock = Any()
    }
}

// Every event is anonymous and sets $geoip_disable; PostHog still sees the connection IP on upload
// unless the receiving project enables Settings -> Project -> "Discard client IP data".

private val postHogHttpClient: HttpClient by lazy { HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).build() }

internal suspend fun defaultPostHogTransport(
    url: String,
    body: ByteArray,
    timeoutMs: Long = 15_000L,
    beforeSend: ((() -> CompletableFuture<HttpResponse<Void>>) -> CompletableFuture<HttpResponse<Void>>?) = { it() },
): Boolean {
    val effectiveTimeoutMs = timeoutMs.coerceAtLeast(1L)
    val request =
        runCatching {
            HttpRequest
                .newBuilder(URI.create(url))
                .timeout(Duration.ofMillis(effectiveTimeoutMs))
                .headers("Content-Type", "application/json", "Content-Encoding", "gzip")
                .POST(HttpRequest.BodyPublishers.ofByteArray(body))
                .build()
        }.getOrNull() ?: return false
    val future = beforeSend { postHogHttpClient.sendAsync(request, HttpResponse.BodyHandlers.discarding()) } ?: return false
    return withTimeoutOrNull(effectiveTimeoutMs) {
        suspendCancellableCoroutine { continuation ->
            continuation.invokeOnCancellation { future.cancel(true) }
            future.whenComplete { response, error ->
                val ok = error == null && runCatching { response.statusCode() in 200..299 }.getOrDefault(false)
                if (continuation.isActive) continuation.resume(ok)
            }
        }
    } ?: false
}

private fun defaultAppRelease(): String = runCatching { NucleusApp.version }.getOrNull()?.takeIf { it.isNotBlank() } ?: "0.0.0-dev"

private fun defaultRendererName(): String = System.getProperty("org.jetbrains.skiko.renderer")?.takeIf { it.isNotBlank() } ?: "unknown"

private val APP_RELEASE_PATTERN = Regex("\\d+\\.\\d+\\.\\d+(?:-(?:dev|(?:alpha|beta|rc)\\.\\d+))?")

private fun safeAppRelease(raw: String): String = raw.trim().takeIf { APP_RELEASE_PATTERN.matches(it) } ?: FILTERED_TEXT

internal fun normalizeOsName(raw: String?): String {
    val os = raw.orEmpty().trim().lowercase()
    return when (os.substringBefore(' ')) {
        "windows" -> "windows"
        "mac", "darwin" -> "macos"
        "linux" -> "linux"
        else -> "unknown"
    }
}

internal fun normalizeArch(raw: String?): String =
    when (raw?.trim()?.lowercase()) {
        "amd64", "x86_64", "x64" -> "x64"
        "aarch64", "arm64" -> "arm64"
        "x86", "i386", "i686" -> "x86"
        else -> "unknown"
    }

private val CONNECTION_ERROR_CATEGORIES = setOf("timeout", "dns", "refused", "tls", "proxy", "auth", "cancelled", "io")
private val UPDATER_ERROR_CATEGORIES =
    setOf(
        "check_failed",
        "download_failed",
        "install_failed",
        "verification_failed",
        "network",
        "http",
        "timeout",
        "cancelled",
        "io",
        "other",
        "unsupported",
    )
private val DESKTOP_RENDERERS = setOf("metal", "opengl", "direct3d", "vulkan", "software", "angle")

private fun normalizeConnectionMode(raw: String): String? = raw.trim().lowercase().takeIf { it == "direct" || it == "local_proxy" }

private fun normalizeErrorCategory(raw: String): String = raw.trim().lowercase().takeIf { it in CONNECTION_ERROR_CATEGORIES } ?: "unknown"

private fun normalizeUpdaterErrorCategory(raw: String): String =
    raw.trim().lowercase().takeIf { it in UPDATER_ERROR_CATEGORIES } ?: FILTERED_TEXT

private fun normalizeRuntime(raw: String): String = raw.trim().lowercase().takeIf { it == "jvm" || it == "native" } ?: "unknown"

private fun normalizeRenderer(raw: String): String = raw.trim().lowercase().takeIf { it in DESKTOP_RENDERERS } ?: "unknown"

class PostHogTelemetryClient(
    private val ringBuffer: TelemetryBatchRingBuffer,
    private val preferences: () -> TelemetryPreferences,
    private val appRelease: String = defaultAppRelease(),
    private val host: String = POSTHOG_HOST,
    private val apiKey: String = POSTHOG_API_KEY,
    private val transport: (suspend (url: String, gzippedBody: ByteArray) -> Boolean)? = null,
    private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO),
    private val preferenceLock: Any = Any(),
    private val beforeDispatch: () -> Unit = {},
    private val renderer: () -> String = ::defaultRendererName,
    private val osName: () -> String? = { System.getProperty("os.name") },
    private val arch: () -> String? = { System.getProperty("os.arch") },
    private val preferenceRevision: () -> Long = { 0L },
    private val quotaFile: File? = null,
    private val now: () -> Long = System::currentTimeMillis,
) {
    private val distinctId: String = UUID.randomUUID().toString()
    private val lock = Any()
    private val uploadMutex = Mutex()
    private val pending = ArrayDeque<JsonObject>()
    private var consecutiveFailures = 0
    private var nextAttemptAtMs = 0L
    private val prettyJson = Json { prettyPrint = true }

    // #268 limits, all under [lock]. Counting happens when an event is admitted, so an upload
    // tried again after an error is never counted twice.
    private val dailyQuota: TelemetryDailyQuota? = quotaFile?.let(::TelemetryDailyQuota)
    private var launchCount = 0
    private var reservedCount = 0
    private val droppedByName = mutableMapOf<String, Int>()

    /** False when the event is over the launch or day limit; over-limit events are dropped, never queued. */
    private fun admitWithinLimits(
        eventName: String,
        bypass: Boolean,
    ): Boolean {
        if (bypass) return true
        val reserved = eventName in TELEMETRY_RESERVED_EVENTS
        val admitted =
            synchronized(lock) {
                val ordinary = launchCount - reservedCount
                val overLaunch =
                    launchCount >= TELEMETRY_LAUNCH_LIMIT ||
                        (!reserved && ordinary >= TELEMETRY_LAUNCH_LIMIT - TELEMETRY_RESERVED_SLOTS)
                if (overLaunch || (dailyQuota != null && !dailyQuota.tryAcquire())) {
                    false
                } else {
                    launchCount++
                    if (reserved) reservedCount++
                    true
                }
            }
        if (!admitted) synchronized(lock) { droppedByName.merge(eventName, 1, Int::plus) }
        return admitted
    }

    private fun droppedTotal(): Int = synchronized(lock) { droppedByName.values.sum() }

    // #270: interaction measurements are summed, not sent one by one. The summary takes no lock
    // the upload holds and does not allocate per call; the hourly event and the session end are
    // the only things that leave.
    private val interactionSummaries = TelemetrySummary()
    private val lastInteractionSummaryMs = AtomicLong(now())

    @Volatile private var interactionConsentSeen = preferences().interactionTiming

    @Volatile private var performanceConsentSeen = preferences().performanceMetrics

    init {
        // The switch rules the summary as it ruled the old event: turning it off throws away what
        // was collected, at once. Watched here so the shutdown preference wipe cannot do it.
        scope.launch {
            while (true) {
                delay(2_000)
                noteInteractionConsent()
                notePerformanceConsent()
            }
        }
    }

    /** Clears collected interaction values when the switch has gone off since the last check. */
    internal fun noteInteractionConsent() {
        val on = preferences().interactionTiming
        if (interactionConsentSeen && !on) interactionSummaries.clear()
        interactionConsentSeen = on
    }

    /** Clears collected spike and window aggregates when the performance switch has gone off (#271). */
    internal fun notePerformanceConsent() {
        val on = preferences().performanceMetrics
        if (performanceConsentSeen && !on) {
            spikeSummaries.clear()
            synchronized(windowLock) { windowAggregates.clear() }
        }
        performanceConsentSeen = on
    }

    // #271: the first spike of each kind in a launch goes out as today; all later ones are summed
    // into one hourly spike_summary. ui_stall goes out at most five times in a launch, once per
    // different top frame; the rest are only counted. Window frame metrics are summed app-wide
    // and leave as one event per 15 minutes.
    private val spikeLock = Any()
    private val spikeFirstSent = mutableSetOf<String>()
    private val spikeSummaries = TelemetrySummary()
    private val lastSpikeSummaryMs = AtomicLong(now())
    private var stallsSent = 0
    private val stallTopFrames = mutableSetOf<String>()

    private class WindowKindAggregate {
        var windows = 0
        var worstP95Ms = 0.0
        var worstMaxMs = 0.0
        var recomposes = 0L
        var lines = 0L
    }

    private val windowLock = Any()
    private val windowAggregates = LinkedHashMap<String, WindowKindAggregate>()
    private val lastWindowMetricsMs = AtomicLong(now())

    private fun admitFirstSpike(name: String): Boolean = synchronized(spikeLock) { spikeFirstSent.add(name) }

    private fun sumSpike(
        name: String,
        value: Double,
        itemCount: Int = 0,
    ) {
        spikeSummaries.record(name, value, itemCount)
        val at = now()
        val last = lastSpikeSummaryMs.get()
        if (at - last >= INTERACTION_SUMMARY_INTERVAL_MS && lastSpikeSummaryMs.compareAndSet(last, at)) {
            flushSpikeSummary()
        }
    }

    /** One hourly `spike_summary`: name, count, largest value, and for slow lines the largest highlight rule count. */
    internal fun flushSpikeSummary() {
        val rows = spikeSummaries.snapshotAndClear()
        if (rows.isEmpty()) return
        enqueueEvent("spike_summary", { it.performanceMetrics }) {
            put(
                "spikes",
                JsonArray(
                    rows.map { row ->
                        buildJsonObject {
                            put("name", row.name)
                            put("count", row.count)
                            // The largest value summed: parse duration, queue depth, GC pause or stall gap, in ms or entries.
                            put("max_value", row.maxMs)
                            // For slow lines: the largest number of highlight rules seen in a summed spike.
                            put("items_max", row.itemsMax)
                        }
                    },
                ),
            )
        }
    }

    fun recordInteraction(
        name: String,
        durationMs: Double,
        itemCount: Int = 0,
    ) {
        if (!preferences().interactionTiming) return
        interactionSummaries.record(name, durationMs, itemCount)
        val at = now()
        val last = lastInteractionSummaryMs.get()
        if (at - last >= INTERACTION_SUMMARY_INTERVAL_MS && lastInteractionSummaryMs.compareAndSet(last, at)) {
            flushInteractionSummary()
        }
    }

    /** Sends the collected interaction values as one `interaction_summary`; nothing collected, nothing sent. */
    internal fun flushInteractionSummary() {
        val rows = interactionSummaries.snapshotAndClear()
        if (rows.isEmpty()) return
        enqueueEvent("interaction_summary", { it.interactionTiming }) {
            put(
                "interactions",
                JsonArray(
                    rows.map { row ->
                        buildJsonObject {
                            put("name", row.name)
                            put("count", row.count)
                            put("avg_ms", row.avgMs)
                            put("p95_ms", row.p95Ms)
                            put("max_ms", row.maxMs)
                            put("items_max", row.itemsMax)
                        }
                    },
                ),
            )
        }
    }

    fun recordTabSwitch(
        durationMs: Double,
        tabCount: Int,
    ) = recordInteraction(InteractionProfiling.TAB_SWITCH, durationMs, tabCount)

    fun recordWindowDragGap(gapMs: Double) = recordInteraction(InteractionProfiling.WINDOW_DRAG_GAP, gapMs)

    fun recordFindInWindow(
        durationMs: Double,
        lineCount: Int,
    ) = recordInteraction(InteractionProfiling.FIND_IN_WINDOW_MS, durationMs, lineCount)

    fun recordUiStall(
        gapMs: Double,
        focusedBefore: Boolean?,
        focusedAfter: Boolean?,
        topFrames: List<String>,
    ) {
        if (!preferences().performanceMetrics) return
        // #271: at most five in a launch, one per different top frame; the rest are only counted.
        val send =
            synchronized(spikeLock) {
                when {
                    stallsSent >= MAX_UI_STALLS_PER_LAUNCH -> {
                        false
                    }

                    topFrames.isEmpty() -> {
                        stallsSent++
                        true
                    }

                    stallTopFrames.add(topFrames.first()) -> {
                        stallsSent++
                        true
                    }

                    else -> {
                        false
                    }
                }
            }
        if (!send) {
            sumSpike("ui_stall", gapMs)
            return
        }
        enqueueEvent("ui_stall", { it.performanceMetrics }) {
            put("gap_ms", gapMs.toTelemetryJson())
            put("focused_before", focusedBefore)
            put("focused_after", focusedAfter)
            put("top_frames", JsonArray(topFrames.take(3).map { JsonPrimitive(it) }))
        }
    }

    internal fun performanceConsentRevision(): Long? =
        synchronized(preferenceLock) { if (preferences().performanceMetrics) preferenceRevision() else null }

    fun recordSessionHealth(
        fps: Double,
        frameMaxMs: Double,
        heapUsedMb: Long,
        heapMaxMb: Long,
        gcDeltaTimeMs: Long,
        windowCount: Int,
        tabCount: Int,
        processCpuPct: Double? = null,
        uiThreadCpuPct: Double? = null,
        gcThreadCpuPct: Double? = null,
        networkThreadCpuPct: Double? = null,
        postGcLiveMb: Double? = null,
        offHeapMb: Double? = null,
        directBufferMb: Double? = null,
        totalScrollbackLines: Int? = null,
        expectedConsentRevision: Long? = null,
        threadCount: Int? = null,
        privateBytesMb: Double? = null,
    ) = enqueueEvent(
        "session_health",
        { it.performanceMetrics },
        expectedConsentRevision = expectedConsentRevision,
        trustedStringProperties =
            totalScrollbackLines?.let { mapOf("scrollback_depth_bucket" to scrollbackDepthBucket(it)) }.orEmpty(),
    ) {
        put("fps", fps.toTelemetryJson())
        put("frame_max_ms", frameMaxMs.toTelemetryJson())
        put("heap_used_mb", heapUsedMb)
        put("heap_max_mb", heapMaxMb)
        put("gc_delta_time_ms", gcDeltaTimeMs)
        put("window_count", windowCount)
        put("tab_count", tabCount)
        putFinite("process_cpu_pct", processCpuPct)
        putFinite("ui_thread_cpu_pct", uiThreadCpuPct)
        putFinite("gc_thread_cpu_pct", gcThreadCpuPct)
        putFinite("network_thread_cpu_pct", networkThreadCpuPct)
        putFinite("post_gc_live_mb", postGcLiveMb)
        putFinite("off_heap_mb", offHeapMb)
        putFinite("direct_buffer_mb", directBufferMb)
        if (threadCount != null) put("thread_count", threadCount)
        putFinite("private_bytes_mb", privateBytesMb)
    }

    fun recordGcPauseSpike(
        gcDeltaTimeMs: Long,
        heapUsedMb: Long,
        heapMaxMb: Long,
        connectedTabs: Int,
        totalScrollbackLines: Int,
    ) {
        if (gcDeltaTimeMs < GC_PAUSE_SPIKE_THRESHOLD_MS) return
        if (!preferences().performanceMetrics) return
        // #271: the first of the kind in a launch goes out as today; later ones are summed.
        if (!admitFirstSpike("gc_pause_spike")) {
            sumSpike("gc_pause_spike", gcDeltaTimeMs.toDouble())
            return
        }
        enqueueEvent(
            "gc_pause_spike",
            { it.performanceMetrics },
            trustedStringProperties = mapOf("scrollback_depth_bucket" to scrollbackDepthBucket(totalScrollbackLines)),
        ) {
            put("gc_delta_time_ms", gcDeltaTimeMs)
            put("heap_used_mb", heapUsedMb)
            put("heap_max_mb", heapMaxMb)
            put("connected_tabs", connectedTabs)
            put("total_scrollback_lines", totalScrollbackLines)
        }
    }

    fun recordWindowFrameMetrics(
        windowName: String?,
        frameP95Ms: Double,
        frameMaxMs: Double,
        recomposeCount: Int,
        lineCount: Int,
        measuredHeightsCount: Int,
    ) {
        // #271: one app-wide event per 15 minutes. Flush-then-sum, so the first sample of a new
        // interval sends the previous interval's aggregate. measuredHeightsCount is not part of
        // the summed wire shape (#271 lists the fields) and is ignored.
        if (!preferences().performanceMetrics) return
        val at = now()
        val last = lastWindowMetricsMs.get()
        if (at - last >= WINDOW_METRICS_INTERVAL_MS && lastWindowMetricsMs.compareAndSet(last, at)) {
            flushWindowFrameMetrics()
        }
        synchronized(windowLock) {
            val aggregate = windowAggregates.getOrPut(anonymizeWindowKind(windowName)) { WindowKindAggregate() }
            aggregate.windows++
            if (frameP95Ms.isFinite() && frameP95Ms > aggregate.worstP95Ms) aggregate.worstP95Ms = frameP95Ms
            if (frameMaxMs.isFinite() && frameMaxMs > aggregate.worstMaxMs) aggregate.worstMaxMs = frameMaxMs
            aggregate.recomposes += recomposeCount
            aggregate.lines += lineCount
        }
    }

    internal fun flushWindowFrameMetrics() {
        val rows =
            synchronized(windowLock) {
                windowAggregates.entries
                    .map { (kind, a) -> WindowKindAggregateRow(kind, a.windows, a.worstP95Ms, a.worstMaxMs, a.recomposes, a.lines) }
                    .also { windowAggregates.clear() }
            }
        if (rows.isEmpty()) return
        enqueueEvent("window_frame_metrics", { it.performanceMetrics }) {
            put(
                "windows",
                JsonArray(
                    rows.map { row ->
                        buildJsonObject {
                            put("window_kind", row.kind)
                            put("window_count", row.windows)
                            put("frame_p95_ms", row.worstP95Ms)
                            put("frame_max_ms", row.worstMaxMs)
                            put("recompose_count", row.recomposes)
                            put("line_count", row.lines)
                        }
                    },
                ),
            )
        }
    }

    private data class WindowKindAggregateRow(
        val kind: String,
        val windows: Int,
        val worstP95Ms: Double,
        val worstMaxMs: Double,
        val recomposes: Long,
        val lines: Long,
    )

    fun recordStreamParseSpike(
        durationMs: Double,
        highlightRuleCount: Int,
        alterationRuleCount: Int,
    ) {
        if (!durationMs.isFinite() || durationMs < STREAM_PARSE_SPIKE_THRESHOLD_MS) return
        if (!preferences().performanceMetrics) return
        // #271: the first of the kind in a launch goes out as today; later ones are summed,
        // carrying the largest number of highlight rules.
        if (!admitFirstSpike("stream_parse_spike")) {
            sumSpike("stream_parse_spike", durationMs, highlightRuleCount)
            return
        }
        enqueueEvent("stream_parse_spike", { it.performanceMetrics }) {
            put("duration_ms", durationMs.toTelemetryJson())
            put("highlight_rule_count", highlightRuleCount)
            put("alteration_rule_count", alterationRuleCount)
        }
    }

    fun recordStreamQueueBacklog(maxQueueDepth: Int) {
        if (maxQueueDepth <= STREAM_QUEUE_BACKLOG_THRESHOLD) return
        if (!preferences().performanceMetrics) return
        if (!admitFirstSpike("stream_queue_backlog")) {
            sumSpike("stream_queue_backlog", maxQueueDepth.toDouble())
            return
        }
        enqueueEvent("stream_queue_backlog", { it.performanceMetrics }) {
            put("max_queue_depth", maxQueueDepth)
        }
    }

    fun recordProxyHandoff(
        durationMs: Double,
        retryCount: Int,
        success: Boolean,
        gateWaitMs: Double = 0.0,
    ) = enqueueEvent("proxy_handoff", { it.performanceMetrics }) {
        put("duration_ms", durationMs.toTelemetryJson())
        put("gate_wait_ms", gateWaitMs.toTelemetryJson())
        put("retry_count", retryCount)
        put("success", success)
    }

    fun recordAppStartup(
        totalMs: Double,
        dbOpenMs: Double,
    ) = enqueueEvent("app_startup", { it.performanceMetrics }) {
        put("total_ms", totalMs.toTelemetryJson())
        put("db_open_ms", dbOpenMs.toTelemetryJson())
    }

    fun recordUpdaterOutcome(
        success: Boolean,
        errorCategory: String? = null,
    ) = enqueueEvent("updater_outcome", { it.performanceMetrics }) {
        put("success", success)
        if (errorCategory != null) put("error_category", normalizeUpdaterErrorCategory(errorCategory))
    }

    private fun JsonObjectBuilder.putFinite(
        key: String,
        value: Double?,
    ) {
        if (value != null && value.isFinite()) put(key, value)
    }

    fun recordConnectionOutcome(
        mode: String,
        sgeSecure: Boolean,
        success: Boolean,
        errorCategory: String?,
        connectMs: Double,
    ) {
        val normalizedMode = normalizeConnectionMode(mode) ?: return
        val normalizedErrorCategory = errorCategory?.let(::normalizeErrorCategory)
        enqueueEvent("connection_outcome", { it.performanceMetrics }, includeSystemProfile = false) {
            put("mode", normalizedMode)
            put("sge_secure", sgeSecure)
            put("success", success)
            if (normalizedErrorCategory != null) put("error_category", normalizedErrorCategory)
            put("connect_ms", connectMs.toTelemetryJson())
        }
    }

    fun recordSessionStart(
        runtime: String,
        displayDpi: Int,
    ) = enqueueEvent("app_session_start", { it.systemProfile }, includeSystemProfile = false) {
        put("os_name", normalizeOsName(osName()))
        put("arch", normalizeArch(arch()))
        put("renderer", normalizeRenderer(renderer()))
        put("runtime", normalizeRuntime(runtime))
        put("display_dpi", displayDpi)
    }

    fun recordSessionEnd(cleanExit: Boolean) {
        // The end of the session sends the rest of the collected values (#270, #271).
        flushInteractionSummary()
        flushSpikeSummary()
        enqueueEvent("app_session_end", { it.systemProfile }, includeSystemProfile = false) {
            put("clean_exit", cleanExit)
            droppedTotal().takeIf { it > 0 }?.let { put("dropped_events", it) }
        }
    }

    private fun enqueueEvent(
        eventName: String,
        enabled: (TelemetryPreferences) -> Boolean,
        includeSystemProfile: Boolean = true,
        expectedConsentRevision: Long? = null,
        trustedStringProperties: Map<String, String> = emptyMap(),
        build: JsonObjectBuilder.() -> Unit,
    ) {
        fun consentOk(): TelemetryPreferences? =
            preferences().takeIf { enabled(it) && (expectedConsentRevision == null || preferenceRevision() == expectedConsentRevision) }
        val prefs = synchronized(preferenceLock) { consentOk() } ?: return
        if (telemetryChannel(appRelease) == "dev") return
        val sanitized =
            buildJsonObject {
                put("\$process_person_profile", false)
                put("app", TELEMETRY_APP_NAME)
                put("app_release", safeAppRelease(appRelease))
                put("channel", telemetryChannel(appRelease))
                put("schema", TELEMETRY_SCHEMA)
                build()
                if (includeSystemProfile && prefs.systemProfile) {
                    put("os_name", normalizeOsName(osName()))
                    put("renderer", normalizeRenderer(renderer()))
                }
            }.withSafeStrings() as JsonObject
        // Internal literals such as scrollback buckets contain characters safeName strips.
        val properties =
            if (trustedStringProperties.isEmpty()) {
                sanitized
            } else {
                JsonObject(sanitized + trustedStringProperties.mapValues { JsonPrimitive(it.value) })
            }
        enqueue(eventName, properties) { consentOk() != null }
    }

    fun submitBugReport(
        summary: String,
        includeMetrics: Boolean = false,
        metricsJson: JsonElement? = null,
    ) {
        if (telemetryChannel(appRelease) == "dev") return
        val properties =
            buildJsonObject {
                put("\$process_person_profile", false)
                put("app", TELEMETRY_APP_NAME)
                put("app_release", safeAppRelease(appRelease))
                put("channel", telemetryChannel(appRelease))
                put("schema", TELEMETRY_SCHEMA)
                put("summary", summary.trim().take(1000))
                if (includeMetrics && metricsJson != null) put("metrics", metricsJson.withSafeStrings())
            }
        enqueue(POSTHOG_BUG_REPORT_EVENT, properties, bypassLimits = true)
        scheduleFlush(force = true)
    }

    fun previewNextPayload(): String =
        synchronized(lock) { prettyJson.encodeToString(JsonElement.serializer(), batchPayload(applyPreferences(pending.toList()))) }

    fun flushAsync() = scheduleFlush(force = false)

    /** Gives just-recorded events a bounded chance to upload before an update restarts the app. */
    suspend fun flushBeforeRestart(timeoutMs: Long = 2_000L) {
        val job = scheduleFlush(force = true)
        withTimeoutOrNull(timeoutMs) { job.join() }
    }

    fun shutdown(timeoutMs: Long = 5_000L) {
        val deadlineNs = System.nanoTime() + timeoutMs.coerceAtLeast(0L) * 1_000_000L

        fun leftMs() = ((deadlineNs - System.nanoTime()) / 1_000_000L).coerceAtLeast(0L)
        val worker =
            thread(isDaemon = true, name = "posthog-shutdown") {
                val flushMs = leftMs().let { (it - minOf(500L, maxOf(150L, it / 3))).coerceAtLeast(0L) }
                if (flushMs > 0L) runBlocking { withTimeoutOrNull(flushMs) { flushOnce(force = true) } }
                scope.coroutineContext[Job]?.cancel()
                val remaining = synchronized(lock) { pending.toList().also { pending.clear() } }.let(::applyPreferences)
                if (remaining.isNotEmpty()) runCatching { saveLocal(remaining) }.getOrNull()
                leftMs().takeIf { it > 0L }?.let { ms ->
                    scope.coroutineContext[Job]?.let { runBlocking { withTimeoutOrNull(ms) { it.cancelAndJoin() } } }
                }
            }
        runCatching { worker.join(leftMs().coerceAtLeast(200L)) }
            .onFailure { if (it is InterruptedException) Thread.currentThread().interrupt() }
        if (worker.isAlive) {
            scope.coroutineContext[Job]?.cancel()
            worker.interrupt()
        }
    }

    /** Re-applies current opt-ins to queued events, since preferences can change after recording. */
    private fun applyPreferences(events: List<JsonObject>): List<JsonObject> {
        val prefs = preferences()
        return events.mapNotNull { event ->
            val props = event["properties"] as? JsonObject
            when ((event["event"] as? JsonPrimitive)?.content) {
                "interaction_summary" -> {
                    if (!prefs.interactionTiming) return@mapNotNull null
                }

                "ui_stall",
                "session_health",
                "connection_outcome",
                "window_frame_metrics",
                "gc_pause_spike",
                "stream_parse_spike",
                "stream_queue_backlog",
                "spike_summary",
                "proxy_handoff",
                "app_startup",
                "updater_outcome",
                -> {
                    if (!prefs.performanceMetrics) return@mapNotNull null
                }

                "app_session_start", "app_session_end" -> {
                    if (!prefs.systemProfile) return@mapNotNull null
                }
            }
            if (prefs.systemProfile ||
                props == null
            ) {
                event
            } else {
                JsonObject(event + ("properties" to JsonObject(props - "os_name" - "renderer")))
            }
        }
    }

    private fun enqueue(
        eventName: String,
        properties: JsonObject,
        bypassLimits: Boolean = false,
        admit: (() -> Boolean)? = null,
    ) {
        if (!admitWithinLimits(eventName, bypassLimits)) return
        val event =
            JsonObject(
                mapOf(
                    "event" to JsonPrimitive(eventName),
                    "distinct_id" to JsonPrimitive(distinctId),
                    "properties" to JsonObject(properties + ("\$geoip_disable" to JsonPrimitive(true))),
                ),
            )

        fun append(): Boolean =
            synchronized(lock) {
                if (pending.size >= 1024) pending.removeFirst()
                pending.addLast(event)
                pending.size >= 50
            }
        val shouldFlush =
            if (admit == null) {
                append()
            } else {
                synchronized(preferenceLock) {
                    if (!admit()) return
                    append()
                }
            }
        if (shouldFlush) scheduleFlush(force = false)
    }

    private fun batchPayload(events: List<JsonObject>) = JsonObject(mapOf("api_key" to JsonPrimitive(apiKey), "batch" to JsonArray(events)))

    private fun scheduleFlush(force: Boolean) =
        scope.launch(Dispatchers.IO) {
            try {
                flushOnce(force)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Throwable) {
                // Best-effort background upload; upload failures are recorded in flushOnce.
            }
        }

    private inline fun sendOrFalse(send: () -> Boolean): Boolean =
        try {
            send()
        } catch (e: CancellationException) {
            throw e
        } catch (_: Throwable) {
            false
        }

    private suspend fun flushOnce(force: Boolean) {
        uploadMutex.withLock {
            val endpoint = "${host.trimEnd('/')}/batch/"
            if (!isHttpsEndpoint(endpoint)) {
                if (synchronized(lock) { pending.isNotEmpty() }) markResult(false)
                return@withLock
            }
            val events =
                synchronized(
                    lock,
                ) { if (pending.isEmpty()) return@withLock else pending.toList().also { pending.clear() } }.let(::applyPreferences)
            if (events.isEmpty()) return@withLock
            runCatching { saveLocal(events) }.onFailure { if (it is CancellationException) throw it }
            if (synchronized(lock) { !force && System.currentTimeMillis() < nextAttemptAtMs }) return@withLock
            while (true) {
                val uploadEvents = applyPreferences(events)
                if (uploadEvents.isEmpty()) return@withLock
                val body = gzip(batchPayload(uploadEvents).toString())
                beforeDispatch()
                var admitted = true
                val ok =
                    if (transport == null) {
                        sendOrFalse {
                            defaultPostHogTransport(endpoint, body) { send ->
                                synchronized(preferenceLock) {
                                    if (applyPreferences(uploadEvents) != uploadEvents) {
                                        admitted = false
                                        null
                                    } else {
                                        send()
                                    }
                                }
                            }
                        }
                    } else {
                        admitted = synchronized(preferenceLock) { applyPreferences(uploadEvents) == uploadEvents }
                        if (admitted) {
                            sendOrFalse { transport(endpoint, body) }
                        } else {
                            false
                        }
                    }
                if (!admitted) continue
                markResult(ok)
                return@withLock
            }
        }
    }

    private fun saveLocal(events: List<JsonObject>) =
        ringBuffer.save("posthog-${System.currentTimeMillis()}", batchPayload(events.map { JsonObject(it - "distinct_id") }).toString())

    private fun isHttpsEndpoint(endpoint: String) =
        runCatching { URI(endpoint).let { it.scheme.equals("https", ignoreCase = true) && !it.host.isNullOrBlank() } }.getOrDefault(false)

    private fun gzip(text: String) =
        ByteArrayOutputStream().also { out -> GZIPOutputStream(out).use { it.write(text.toByteArray(Charsets.UTF_8)) } }.toByteArray()

    private fun markResult(uploaded: Boolean) {
        synchronized(lock) {
            val failures = consecutiveFailures
            consecutiveFailures = if (uploaded) 0 else (failures + 1).coerceAtMost(16)
            nextAttemptAtMs =
                if (uploaded) 0L else System.currentTimeMillis() + (30_000L shl failures.coerceAtMost(6)).coerceAtMost(30 * 60_000L)
        }
    }
}
