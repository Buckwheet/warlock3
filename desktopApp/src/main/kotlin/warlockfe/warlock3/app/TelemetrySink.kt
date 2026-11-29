package warlockfe.warlock3.app

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.io.File

internal interface TelemetrySink {
    fun runStarted(runId: Long) {}

    fun runStopped() {}

    fun sample(sample: PerformanceSample) {}

    fun flush(timeoutMs: Long): Boolean = true

    object Off : TelemetrySink
}

/** Creates no directory until a run starts. */
internal fun telemetryForProcess(
    dataDir: File,
    pid: Long,
): TelemetrySink = RecorderSink(TelemetryRecorder(File(dataDir, "telemetry-$pid"), pid))

internal class RecorderSink(
    private val recorder: TelemetryRecorder,
) : TelemetrySink {
    override fun runStarted(runId: Long) = recorder.runStarted(runId)

    override fun runStopped() = recorder.runStopped()

    override fun sample(sample: PerformanceSample) = recorder.recordSample(sample.toTelemetryBody())

    override fun flush(timeoutMs: Long): Boolean = recorder.flush(timeoutMs)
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
