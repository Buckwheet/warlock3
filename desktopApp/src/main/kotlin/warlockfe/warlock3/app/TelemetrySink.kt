package warlockfe.warlock3.app

import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import warlockfe.warlock3.compose.ui.window.StreamProfileSnapshot
import warlockfe.warlock3.compose.ui.window.StreamStallEvent
import warlockfe.warlock3.wrayth.network.FeedProfileSnapshot
import warlockfe.warlock3.wrayth.network.FeedStallEvent
import java.io.File

internal interface TelemetrySink {
    fun runStarted(runId: Long) {}

    fun runStopped() {}

    fun sample(sample: PerformanceSample) {}

    fun streamReport(report: StreamProfileSnapshot) {}

    fun streamStall(event: StreamStallEvent) {}

    fun feedReport(report: FeedProfileSnapshot) {}

    fun feedStall(event: FeedStallEvent) {}

    fun frameStall(event: FrameStallEvent) {}

    /** A frame gap longer than the idle cap: the window was not drawing. Counted, never emitted as an event. */
    fun frameGapIdle() {}

    fun flush(timeoutMs: Long): Boolean = true

    /** Help -> Performance -> Capture diagnostics. False when no capture was queued. */
    fun captureDiagnostics(): Boolean = false

    object Off : TelemetrySink
}

/** Creates no directory until a run starts. */
internal fun telemetryForProcess(
    dataDir: File,
    pid: Long,
    registry: MetricRegistry = MetricRegistry(),
    selectionStats: () -> SelectionStats? = { null },
): TelemetrySink {
    val dir = File(dataDir, "telemetry-$pid")
    val recorder =
        TelemetryRecorder(
            dir,
            pid,
            registry = registry,
            diagnosticsFactory = { onCaptured, onFailure ->
                DiagnosticsCapture(File(dir, "diag"), pid, jdkHistogramSource(), jdkThreadDumpSource(), onCaptured, onFailure)
            },
        )
    return RecorderSink(
        recorder,
        PipelineHistograms(registry),
        UncaughtExceptionTelemetry(RecorderUncaughtSink(recorder, registry)) { error, thread ->
            val stats = runCatching { selectionStats() }.getOrNull() // a failing provider must not lose the event
            uncaughtExceptionBody(error, thread, stats, stats?.windowName, null, System.currentTimeMillis())
        },
    )
}

internal class RecorderUncaughtSink(
    private val recorder: TelemetryRecorder,
    registry: MetricRegistry,
) : UncaughtSink {
    private val counter = registry.counter(UNCAUGHT_COUNTER)

    override fun recordUncaught(body: JsonObject) = recorder.recordEvent("uncaught_exception", body)

    override fun requestDiagnostics(): Boolean = recorder.requestDiagnostics(UNCAUGHT_TRIGGER, manual = true)

    override fun flush(timeoutMs: Long): Boolean = recorder.flush(timeoutMs)

    override fun countUncaught() {
        counter.incrementAndGet()
    }
}

internal class RecorderSink(
    private val recorder: TelemetryRecorder,
    private val pipeline: PipelineHistograms? = null,
    private val uncaught: UncaughtExceptionTelemetry? = null,
) : TelemetrySink {
    override fun runStarted(runId: Long) {
        recorder.runStarted(runId)
        uncaught?.start()
    }

    override fun runStopped() {
        uncaught?.stop()
        recorder.runStopped()
    }

    override fun sample(sample: PerformanceSample) = recorder.recordSample(sample.toTelemetryBody())

    override fun streamReport(report: StreamProfileSnapshot) {
        pipeline?.onStreamReport(report)
        recorder.recordEvent("stream_report", report.toTelemetryBody())
    }

    override fun streamStall(event: StreamStallEvent) {
        pipeline?.onStreamStall()
        recorder.recordEvent("stream_stall", event.toTelemetryBody())
    }

    override fun feedReport(report: FeedProfileSnapshot) {
        pipeline?.onFeedReport(report)
        recorder.recordEvent("feed_report", report.toTelemetryBody())
    }

    override fun feedStall(event: FeedStallEvent) {
        pipeline?.onFeedStall()
        recorder.recordEvent("feed_stall", event.toTelemetryBody())
    }

    override fun frameStall(event: FrameStallEvent) = recorder.recordEvent("frame_stall", event.toTelemetryBody())

    override fun frameGapIdle() {
        pipeline?.onFrameGapIdle()
    }

    override fun flush(timeoutMs: Long): Boolean = recorder.flush(timeoutMs)

    override fun captureDiagnostics(): Boolean = recorder.requestManualDiagnostics()
}

internal fun PerformanceSample.toTelemetryBody(): JsonObject =
    buildJsonObject {
        put("sampledAt", timestamp)
        put("windows", windowCount)
        put("tabs", tabCount)
        put("connected", connectedTabCount)
        put("heapUsedMb", heapUsedMb)
        put("heapCommittedMb", heapCommittedMb)
        put("heapMaxMb", heapMaxMb)
        put("nonHeapUsedMb", nonHeapUsedMb)
        put("threads", threads)
        put("gcCount", gcCount)
        put("gcDeltaCount", gcDeltaCount)
        put("gcDeltaTimeMs", gcDeltaTimeMs)
        put("fps", fps.toTelemetryJson())
        put("frameMaxMs", frameMaxMs.toTelemetryJson())
    }

internal fun StreamProfileSnapshot.toTelemetryBody(): JsonObject =
    buildJsonObject {
        put("tag", tag)
        put("ops", ops)
        put("windowMs", windowMs)
        put("avgWaitMs", avgWaitMs.toTelemetryJson())
        put("maxWaitMs", maxWaitMs.toTelemetryJson())
        put("avgExecMs", avgExecMs.toTelemetryJson())
        put("maxExecMs", maxExecMs.toTelemetryJson())
        put("peakDepth", peakDepth)
        put("flushCount", flushCount)
        put("avgFlushMs", avgFlushMs.toTelemetryJson())
        put("maxFlushMs", maxFlushMs.toTelemetryJson())
    }

internal fun StreamStallEvent.toTelemetryBody(): JsonObject =
    buildJsonObject {
        put("tag", tag)
        put("label", label)
        put("waitedMs", waitedMs.toTelemetryJson())
        put("queueDepth", queueDepth)
    }

internal fun FeedProfileSnapshot.toTelemetryBody(): JsonObject =
    buildJsonObject {
        put("tag", tag)
        put("lines", lines)
        put("chars", chars)
        put("events", events)
        put("windowMs", windowMs)
        put("avgParseUs", avgParseUs.toTelemetryJson())
        put("maxParseMs", maxParseMs.toTelemetryJson())
        put("avgDispatchUs", avgDispatchUs.toTelemetryJson())
        put("maxDispatchMs", maxDispatchMs.toTelemetryJson())
    }

internal fun FeedStallEvent.toTelemetryBody(): JsonObject =
    buildJsonObject {
        put("tag", tag)
        put("stage", stage)
        put("durationMs", durationMs.toTelemetryJson())
    }

internal fun FrameStallEvent.toTelemetryBody(): JsonObject =
    buildJsonObject {
        put("gapMs", gapMs.toTelemetryJson())
        put("focusedBefore", focusedBefore.toTelemetryJson())
        put("focusedAfter", focusedAfter.toTelemetryJson())
        putJsonArray("stack") { stack.forEach { add(it) } }
        put("stackAtMs", stackAtMs.toTelemetryJson())
        putJsonArray("mainStack") { mainStack.forEach { add(it) } }
        put("stackThreadName", stackThreadName?.let { JsonPrimitive(it) } ?: JsonNull)
        put("mainStackThreadName", mainStackThreadName?.let { JsonPrimitive(it) } ?: JsonNull)
    }

private fun Boolean?.toTelemetryJson(): JsonElement = this?.let { JsonPrimitive(it) } ?: JsonNull
