package warlockfe.warlock3.app

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.io.File

internal const val TELEMETRY_INTERVAL_MS = 5_000L

internal data class TelemetrySession(
    val build: String,
    val nativeImage: Boolean,
    val maxHeapMb: Long,
    val os: String,
    val intervalMs: Long,
)

internal fun currentTelemetrySession(): TelemetrySession =
    TelemetrySession(
        build = "unknown",
        nativeImage = System.getProperty("org.graalvm.nativeimage.imagecode") != null,
        maxHeapMb = Runtime.getRuntime().maxMemory() / (1024L * 1024L),
        os = "${System.getProperty("os.name")} ${System.getProperty("os.version")}",
        intervalMs = TELEMETRY_INTERVAL_MS,
    )

internal fun TelemetrySession.toJson(): JsonObject =
    buildJsonObject {
        put("build", build)
        put("jvm", if (nativeImage) "native" else "jvm")
        put("maxHeapMb", maxHeapMb)
        put("os", os)
        put("intervalMs", intervalMs)
    }

private val defaultCapabilities =
    buildJsonObject {
        put("heapMemory", true)
        put("nonHeapMemory", true)
        put("threadCount", true)
        put("gc", true)
    }

internal class TelemetryRecorder(
    private val dir: File,
    private val pid: Long,
    private val clock: () -> Long = System::currentTimeMillis,
    maxStreamBytes: Long = MAX_STREAM_BYTES,
    queueCapacity: Int = QUEUE_CAPACITY,
    internal val queue: TelemetryWriterQueue = TelemetryWriterQueue(queueCapacity),
    private val session: TelemetrySession = currentTelemetrySession(),
    private val registry: MetricRegistry = MetricRegistry(),
    private val alertEngine: AlertEngine = AlertEngine(defaultDetectors()),
    private val diagnosticsFactory: (
        (
            onCaptured: (Long, String, String) -> Unit,
            onFailure: (Throwable) -> Unit,
        ) -> DiagnosticsCapture
    )? = null,
) {
    private val samples = TelemetryJsonlStream(File(dir, "samples.jsonl"), maxStreamBytes)
    private val events = TelemetryJsonlStream(File(dir, "events.jsonl"), maxStreamBytes)
    private val snapshotFile = File(dir, "snapshot.json")
    private var snapshotSeq = 0L

    private val diagnostics: DiagnosticsCapture? =
        diagnosticsFactory?.invoke(
            {
                run,
                file,
                trigger,
                ->
                queue.offer {
                    writeEvent(
                        run,
                        "diag_captured",
                        buildJsonObject {
                            put("file", file)
                            put("trigger", trigger)
                        },
                    )
                }
            },
            { queue.errors.incrementAndGet() },
        )

    private fun capabilities(): JsonObject = JsonObject(defaultCapabilities + registry.capabilitiesJson())

    // Written on the caller thread (under the monitor lock); read when a record is enqueued.
    private var enqueuedRun = 0L

    private var lastMetrics: JsonElement = JsonObject(emptyMap())
    private var lastAlerts: List<TelemetryAlert> = emptyList()

    @Volatile private var runActive = false

    fun runStarted(runId: Long) {
        enqueuedRun = runId
        runActive = true
        queue.offer {
            samples.resetSeq()
            events.resetSeq()
            snapshotSeq = 0L
            alertEngine.reset()
            diagnostics?.resetSession()
        }
        queue.offer { writeEvent(runId, "session", JsonObject(session.toJson() + mapOf("capabilities" to capabilities()))) }
    }

    fun runStopped() {
        runActive = false
        val run = enqueuedRun
        queue.offer { writeEvent(run, "run_stopped", JsonObject(emptyMap())) }
    }

    fun recordSample(body: JsonObject) {
        val run = enqueuedRun
        val metrics = registry.snapshotJson()
        queue.offer {
            val counters = telemetryCounters()
            val bodyWithRun = JsonObject(mapOf("runId" to JsonPrimitive(run)) + body.filterKeys { it != "runId" } + ("metrics" to metrics))
            writeLine(samples, run, JsonObject(bodyWithRun + counters))
            val input = DetectorInput(samples.lastSeq, clock(), session.intervalMs, body, metrics, counters)
            alertEngine.onSample(input).forEach { alert ->
                writeEvent(run, "alert", alert.toJson())
                if (isDiagnosticsTrigger(
                        alert.code,
                        alert.state,
                    )
                ) {
                    diagnostics?.request(run, alert.code, false, metrics, alertEngine.activeAlerts())
                }
            }
            writeSnapshot(run, bodyWithRun, counters, metrics, alertEngine.activeAlerts())
        }
    }

    fun recordEvent(
        kind: String,
        body: JsonObject,
    ) {
        val run = enqueuedRun
        queue.offer { writeEvent(run, kind, body) }
    }

    fun flush(timeoutMs: Long): Boolean = queue.flush(timeoutMs)

    /** Any thread. False when no run is active. True means queued; the limiter may still refuse on the writer thread. */
    fun requestManualDiagnostics(): Boolean = requestDiagnostics("manual", manual = true)

    /** Any thread. False when no run is active. The trigger names the bundle; `manual` skips only the cooldown. */
    fun requestDiagnostics(
        trigger: String,
        manual: Boolean,
    ): Boolean {
        if (!runActive) return false
        val run = enqueuedRun
        queue.offer { diagnostics?.request(run, trigger, manual, lastMetrics, lastAlerts) }
        return true
    }

    private fun writeEvent(
        run: Long,
        kind: String,
        body: JsonObject,
    ) = writeLine(
        events,
        run,
        buildJsonObject {
            put("kind", kind)
            body.forEach { (k, v) -> put(k, v) }
        },
    )

    /**
     * Telemetry counters read from the writer queue at write time. [telemetryOverheadMs] is the
     * writer time accumulated since the previous sample record was written; this write does not
     * count its own time yet.
     */
    private fun telemetryCounters(): JsonObject =
        buildJsonObject {
            put("telemetryOverheadMs", (queue.takeOverheadNanos() / 1_000_000.0).toTelemetryJson())
            put("telemetryDropped", queue.dropped.get())
            put("telemetryErrors", queue.errors.get())
        }

    private fun writeSnapshot(
        run: Long,
        latest: JsonObject,
        counters: JsonObject,
        metrics: JsonElement,
        alerts: List<TelemetryAlert>,
    ) {
        lastMetrics = metrics
        lastAlerts = alerts
        val now = clock()
        snapshotSeq += 1
        val snapshot =
            buildJsonObject {
                put("writtenAtEpochMs", now)
                put("intervalMs", TELEMETRY_INTERVAL_MS)
                put(
                    "lastSeq",
                    buildJsonObject {
                        put("samples", samples.lastSeq)
                        put("events", events.lastSeq)
                    },
                )
                put("latestSample", latest)
                put("session", session.toJson())
                put("metrics", metrics)
                put("capabilities", capabilities())
                put("activeAlerts", JsonArray(alerts.map { it.toJson() }))
                counters.forEach { (k, v) -> put(k, v) }
            }
        writeAtomically(snapshotFile, telemetryLine(pid, run, snapshotSeq, now, snapshot))
    }

    private fun writeLine(
        stream: TelemetryJsonlStream,
        run: Long,
        body: JsonObject,
    ) {
        dir.mkdirs()
        stream.append { seq -> telemetryLine(pid, run, seq, clock(), body) }
    }
}
