package warlockfe.warlock3.app

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.io.File

internal const val TELEMETRY_INTERVAL_MS = 5_000L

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
    private val snapshotFile = File(dir, "snapshot.json")
    private var snapshotSeq = 0L

    // Written on the caller thread (under the monitor lock); read when a record is enqueued.
    private var enqueuedRun = 0L

    fun runStarted(runId: Long) {
        enqueuedRun = runId
        queue.offer {
            samples.resetSeq()
            events.resetSeq()
            snapshotSeq = 0L
        }
    }

    fun runStopped() {
        val run = enqueuedRun
        queue.offer { writeEvent(run, "run_stopped", JsonObject(emptyMap())) }
    }

    fun recordSample(body: JsonObject) {
        val run = enqueuedRun
        queue.offer {
            writeLine(samples, run, body)
            writeSnapshot(run, body)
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

    private fun writeSnapshot(
        run: Long,
        latest: JsonObject,
    ) {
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
