package warlockfe.warlock3.app

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import java.io.File
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

// Test-local poller: reads the retained files oldest first (.3, .2, .1, current), keeps (runId, lastSeq).
private class CursorPoller(
    private val dir: File,
    private val stream: String,
) {
    var runId: Long? = null
    var lastSeq = 0L
    val seen = mutableListOf<Pair<Long, Long>>() // (runId, seq) in order

    fun poll() {
        val names = listOf("$stream.3", "$stream.2", "$stream.1", stream)
        for (name in names) {
            val f = File(dir, name)
            if (!f.exists()) continue
            f.readLines().filter { it.isNotBlank() }.forEach { line ->
                val o = Json.parseToJsonElement(line).jsonObject
                val run = o["runId"]!!.jsonPrimitive.content.toLong()
                val seq = o["seq"]!!.jsonPrimitive.content.toLong()
                if (run != runId) {
                    runId = run
                    lastSeq = 0L
                }
                if (seq > lastSeq) {
                    seen += run to seq
                    lastSeq = seq
                }
            }
        }
    }
}

class TelemetryContractTest {
    private fun sampleBody(): JsonObject = buildJsonObject { put("blob", "x".repeat(900)) }

    private fun writeBatch(
        recorder: TelemetryRecorder,
        count: Int,
    ) {
        repeat(count) { recorder.recordSample(sampleBody()) }
        assertTrue(recorder.flush(5000))
    }

    @Test
    fun `the poller follows samples across rotations with no gap`() {
        val dir = Files.createTempDirectory("telemetry-contract-test").toFile()
        try {
            val recorder = TelemetryRecorder(dir, pid = 1, maxStreamBytes = 4_000, queueCapacity = 1024)
            val poller = CursorPoller(dir, "samples.jsonl")
            recorder.runStarted(1)
            var rotationSeen = false
            repeat(4) {
                writeBatch(recorder, 10)
                poller.poll()
                if (File(dir, "samples.jsonl.1").exists()) rotationSeen = true
            }
            val run1 = poller.seen.filter { it.first == 1L }.map { it.second }
            assertEquals((1L..40L).toList(), run1)
            assertTrue(rotationSeen, "expected at least one rotation")
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun `a restart is seen as a new run and seq restarts`() {
        val dir = Files.createTempDirectory("telemetry-contract-test").toFile()
        try {
            val recorder = TelemetryRecorder(dir, pid = 1, maxStreamBytes = 4_000, queueCapacity = 1024)
            val poller = CursorPoller(dir, "samples.jsonl")
            recorder.runStarted(1)
            writeBatch(recorder, 5)
            poller.poll()
            recorder.runStarted(2)
            writeBatch(recorder, 5)
            poller.poll()
            assertTrue(poller.seen.contains(2L to 1L))
            val run1Entries = poller.seen.filter { it.first == 1L }
            assertEquals(run1Entries.size, run1Entries.distinct().size)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun `no record is repeated`() {
        val dir = Files.createTempDirectory("telemetry-contract-test").toFile()
        try {
            val recorder = TelemetryRecorder(dir, pid = 1, maxStreamBytes = 4_000, queueCapacity = 1024)
            val poller = CursorPoller(dir, "samples.jsonl")
            recorder.runStarted(1)
            repeat(4) {
                writeBatch(recorder, 10)
                poller.poll()
            }
            assertEquals(poller.seen.distinct().size, poller.seen.size)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun `every line of every file has the header`() {
        val dir = Files.createTempDirectory("telemetry-contract-test").toFile()
        try {
            val recorder = TelemetryRecorder(dir, pid = 1, maxStreamBytes = 4_000, queueCapacity = 1024)
            recorder.runStarted(1)
            writeBatch(recorder, 10)
            recorder.recordEvent("stream_stall", buildJsonObject { put("ms", 250) })
            assertTrue(recorder.flush(5000))
            for (name in listOf("samples.jsonl", "events.jsonl", "snapshot.json")) {
                val f = File(dir, name)
                assertTrue(f.exists())
                val lines = f.readLines().filter { it.isNotBlank() }
                for (line in lines) {
                    val o = Json.parseToJsonElement(line).jsonObject
                    for (key in listOf("schemaVersion", "pid", "runId", "seq", "tsEpochMs", "tsIso")) {
                        assertTrue(o.containsKey(key), "$name line missing $key: $line")
                    }
                }
            }
        } finally {
            dir.deleteRecursively()
        }
    }

    private fun eventRecordsOldestFirst(dir: File): List<JsonObject> =
        listOf("events.jsonl.3", "events.jsonl.2", "events.jsonl.1", "events.jsonl")
            .map { File(dir, it) }
            .filter { it.exists() }
            .flatMap { f -> f.readLines().filter { it.isNotBlank() }.map { Json.parseToJsonElement(it).jsonObject } }

    @Test
    fun `the events stream has no seq gap across rotations`() {
        val dir = Files.createTempDirectory("telemetry-contract-test").toFile()
        try {
            val recorder = TelemetryRecorder(dir, pid = 1, maxStreamBytes = 4_000, queueCapacity = 1024)
            recorder.runStarted(1)              // session event is seq 1
            repeat(8) { recorder.recordEvent("stream_stall", sampleBody()) }
            assertTrue(recorder.flush(5000))
            assertTrue(File(dir, "events.jsonl.1").exists(), "expected an events rotation")
            val seqs = eventRecordsOldestFirst(dir).map { (it["seq"] as JsonPrimitive).content.toLong() }
            assertEquals((1L..seqs.size.toLong()).toList(), seqs)
            assertEquals(seqs.distinct().size, seqs.size)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun `a new run restarts the events seq at 1 under a new runId`() {
        val dir = Files.createTempDirectory("telemetry-contract-test").toFile()
        try {
            val recorder = TelemetryRecorder(dir, pid = 1, maxStreamBytes = 4_000, queueCapacity = 1024)
            recorder.runStarted(1)
            recorder.recordEvent("stream_stall", sampleBody())
            recorder.recordEvent("stream_stall", sampleBody())
            recorder.runStarted(2)
            recorder.recordEvent("stream_stall", sampleBody())
            recorder.recordEvent("stream_stall", sampleBody())
            assertTrue(recorder.flush(5000))
            val records = eventRecordsOldestFirst(dir)
            val run1 = records.filter { (it["runId"] as JsonPrimitive).content.toLong() == 1L }
            val run2 = records.filter { (it["runId"] as JsonPrimitive).content.toLong() == 2L }
            val run2Seqs = run2.map { (it["seq"] as JsonPrimitive).content.toLong() }
            assertEquals((1L..run2Seqs.size.toLong()).toList(), run2Seqs)
            assertEquals(1L, run2Seqs.first())
            val run1Ids = run1.map { (it["runId"] as JsonPrimitive).content }.distinct()
            val run2Ids = run2.map { (it["runId"] as JsonPrimitive).content }.distinct()
            assertNotEquals(run1Ids, run2Ids)
            assertTrue(run1Ids.contains("1") && run2Ids.contains("2"))
            val run1Pairs = run1.map { (it["runId"] as JsonPrimitive).content to (it["seq"] as JsonPrimitive).content.toLong() }.toSet()
            val run2Pairs = run2.map { (it["runId"] as JsonPrimitive).content to (it["seq"] as JsonPrimitive).content.toLong() }
            for (p in run2Pairs) assertTrue(p !in run1Pairs, "run-2 reissued a run-1 (runId, seq) pair")
            assertTrue(run1.isNotEmpty())
        } finally {
            dir.deleteRecursively()
        }
    }
}
