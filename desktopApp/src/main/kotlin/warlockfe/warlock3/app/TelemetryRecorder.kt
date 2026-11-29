package warlockfe.warlock3.app

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.io.File

internal class TelemetryRecorder(
    private val dir: File,
    private val pid: Long,
    private val clock: () -> Long = System::currentTimeMillis,
    maxStreamBytes: Long = MAX_STREAM_BYTES,
    queueCapacity: Int = QUEUE_CAPACITY,
    internal val queue: TelemetryWriterQueue = TelemetryWriterQueue(queueCapacity),
) {
    private val samples = TelemetryJsonlStream(File(dir, "samples.jsonl"), maxStreamBytes)
    private val events = TelemetryJsonlStream(File(dir, "events.jsonl"), maxStreamBytes)

    // Written on the caller thread (under the monitor lock); read when a record is enqueued.
    private var enqueuedRun = 0L

    fun runStarted(runId: Long) {
        enqueuedRun = runId
        queue.offer {
            samples.resetSeq()
            events.resetSeq()
        }
    }

    fun runStopped() {
        val run = enqueuedRun
        queue.offer { writeEvent(run, "run_stopped", JsonObject(emptyMap())) }
    }

    fun recordSample(body: JsonObject) {
        val run = enqueuedRun
        queue.offer { writeLine(samples, run, body) }
    }

    fun recordEvent(
        kind: String,
        body: JsonObject,
    ) {
        val run = enqueuedRun
        queue.offer { writeEvent(run, kind, body) }
    }

    fun flush(timeoutMs: Long): Boolean = queue.flush(timeoutMs)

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

    private fun writeLine(
        stream: TelemetryJsonlStream,
        run: Long,
        body: JsonObject,
    ) {
        dir.mkdirs()
        stream.append { seq -> telemetryLine(pid, run, seq, clock(), body) }
    }
}
