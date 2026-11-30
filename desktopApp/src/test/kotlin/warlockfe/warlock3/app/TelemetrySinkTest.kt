package warlockfe.warlock3.app

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import warlockfe.warlock3.compose.ui.window.StreamProfileSnapshot
import warlockfe.warlock3.compose.ui.window.StreamProfiling
import warlockfe.warlock3.compose.ui.window.StreamStallEvent
import warlockfe.warlock3.wrayth.network.FeedProfileSnapshot
import warlockfe.warlock3.wrayth.network.FeedProfiling
import warlockfe.warlock3.wrayth.network.FeedStallEvent
import java.io.File
import java.nio.file.Files
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class TelemetrySinkTest {
    @AfterTest
    fun restoreProfilers() {
        StreamProfiling.enabled = false
        FeedProfiling.enabled = false
    }

    private fun readLines(file: File): List<JsonObject> =
        file.readLines().filter { it.isNotBlank() }.map { Json.parseToJsonElement(it) as JsonObject }

    @Test
    fun `a CSV-sampler row produces one samples jsonl record for the run`() {
        val dir = Files.createTempDirectory("telemetry-sink-test").toFile()
        try {
            val telemetry = telemetryForProcess(dir, 1)
            val monitor = PerformanceMonitor(telemetry = telemetry)
            monitor.setEnabled(true)
            val runId = monitor.state.value.runId
            val csvFile = File(dir, "out.csv")
            val result = monitor.sampleAndAppend(csvFile, 2, 5, 3, runId)
            assertTrue(result != null && result.second)
            assertTrue(telemetry.flush(5000))

            val lines = readLines(File(File(dir, "telemetry-1"), "samples.jsonl"))
            assertEquals(1, lines.size)
            assertEquals(2, (lines[0]["windows"] as JsonPrimitive).content.toInt())
            assertEquals(runId, (lines[0]["runId"] as JsonPrimitive).content.toLong())
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun `manual Sample now writes no telemetry record`() {
        val dir = Files.createTempDirectory("telemetry-sink-test").toFile()
        try {
            val telemetry = telemetryForProcess(dir, 1)
            val monitor = PerformanceMonitor(telemetry = telemetry)
            monitor.setEnabled(true)
            monitor.sample(1, 1, 0)
            assertTrue(telemetry.flush(5000))

            val samples = File(File(dir, "telemetry-1"), "samples.jsonl")
            assertFalse(samples.exists() && samples.readLines().any { it.isNotBlank() })
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun `profiling off creates no telemetry directory`() {
        val dir = Files.createTempDirectory("telemetry-sink-test").toFile()
        try {
            val telemetry = telemetryForProcess(dir, 1)
            val monitor = PerformanceMonitor(telemetry = telemetry)
            val result = monitor.sampleAndAppend(File(dir, "out.csv"), 2, 5, 3, monitor.state.value.runId)
            assertEquals(null, result)
            assertFalse(File(dir, "telemetry-1").exists())
        } finally {
            dir.deleteRecursively()
        }
    }

    private fun streamSnapshot(
        tag: String = "main",
        runId: Long,
        topOps: String = "say",
    ) = StreamProfileSnapshot(
        tag = tag,
        ops = 10,
        windowMs = 5_000,
        avgWaitMs = 0.5,
        maxWaitMs = 2.0,
        avgExecMs = 0.1,
        maxExecMs = 1.0,
        peakDepth = 3,
        topOps = topOps,
        runId = runId,
        flushCount = 1,
        avgFlushMs = 0.4,
        maxFlushMs = 0.9,
    )

    private fun streamStallEvent(
        tag: String = "main",
        runId: Long,
    ) = StreamStallEvent(
        tag = tag,
        label = "say",
        waitedMs = 22.5,
        queueDepth = 4,
        timestamp = "2026-11-26T00:00:01Z",
        runId = runId,
    )

    private fun feedReport(
        tag: String = "main",
        runId: Long,
    ) = FeedProfileSnapshot(
        tag = tag,
        lines = 10,
        chars = 250L,
        events = 12,
        windowMs = 5_000,
        avgParseUs = 120.5,
        maxParseMs = 3.5,
        avgDispatchUs = 80.25,
        maxDispatchMs = 2.0,
        runId = runId,
    )

    private fun feedStallEvent(
        tag: String = "main",
        runId: Long,
        detail: String = "chars=40 events=1",
    ) = FeedStallEvent(
        tag = tag,
        stage = "parse",
        durationMs = 22.5,
        detail = detail,
        timestamp = "2026-11-26T00:00:02Z",
        runId = runId,
    )

    @Test
    fun `each report and stall becomes one events jsonl line with its kind`() {
        val dir = Files.createTempDirectory("telemetry-sink-test").toFile()
        try {
            val telemetry = telemetryForProcess(dir, 1)
            val monitor = PerformanceMonitor(telemetry = telemetry)
            monitor.setEnabled(true)
            val runId = monitor.state.value.runId
            monitor.recordStreamReport(streamSnapshot(runId = runId))
            monitor.recordStall(streamStallEvent(runId = runId))
            monitor.recordFeedReport(feedReport(runId = runId))
            monitor.recordFeedStall(feedStallEvent(runId = runId))
            assertTrue(telemetry.flush(5000))

            val lines = readLines(File(File(dir, "telemetry-1"), "events.jsonl"))
            val kinds = lines.map { (it["kind"] as JsonPrimitive).content }
            assertEquals(1, kinds.count { it == "stream_report" })
            assertEquals(1, kinds.count { it == "stream_stall" })
            assertEquals(1, kinds.count { it == "feed_report" })
            assertEquals(1, kinds.count { it == "feed_stall" })
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun `a stale-run report writes nothing`() {
        val dir = Files.createTempDirectory("telemetry-sink-test").toFile()
        try {
            val telemetry = telemetryForProcess(dir, 1)
            val monitor = PerformanceMonitor(telemetry = telemetry)
            monitor.setEnabled(true)
            monitor.recordStreamReport(streamSnapshot(runId = monitor.state.value.runId + 1))
            assertTrue(telemetry.flush(5000))

            val events = File(File(dir, "telemetry-1"), "events.jsonl")
            val kinds = if (events.exists()) readLines(events).map { (it["kind"] as JsonPrimitive).content } else emptyList()
            assertFalse(kinds.contains("stream_report"))
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun `free text never reaches a file`() {
        val dir = Files.createTempDirectory("telemetry-sink-test").toFile()
        try {
            val telemetry = telemetryForProcess(dir, 1)
            val monitor = PerformanceMonitor(telemetry = telemetry)
            monitor.setEnabled(true)
            val runId = monitor.state.value.runId
            monitor.recordStreamReport(streamSnapshot(runId = runId, topOps = "SECRET-PLANT-TOPOPS"))
            monitor.recordStall(streamStallEvent(runId = runId))
            monitor.recordFeedReport(feedReport(runId = runId))
            monitor.recordFeedStall(feedStallEvent(runId = runId, detail = "SECRET-PLANT-DETAIL"))
            assertTrue(telemetry.flush(5000))

            val telemetryDir = File(dir, "telemetry-1")
            telemetryDir.walkTopDown().filter { it.isFile }.forEach { file ->
                val content = file.readText()
                assertFalse(content.contains("SECRET-PLANT-TOPOPS"), "planted topOps leaked into $file")
                assertFalse(content.contains("SECRET-PLANT-DETAIL"), "planted detail leaked into $file")
            }
            val lines = readLines(File(telemetryDir, "events.jsonl"))
            lines.filter { (it["kind"] as JsonPrimitive).content == "stream_report" }.forEach { line ->
                assertFalse(line.containsKey("topOps"), "stream_report must not carry topOps")
            }
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun `stopping profiling enqueues run_stopped`() {
        val dir = Files.createTempDirectory("telemetry-sink-test").toFile()
        try {
            val telemetry = telemetryForProcess(dir, 1)
            val monitor = PerformanceMonitor(telemetry = telemetry)
            monitor.setEnabled(true)
            monitor.setEnabled(false)
            assertTrue(telemetry.flush(5000))

            val events = readLines(File(File(dir, "telemetry-1"), "events.jsonl"))
            assertEquals("run_stopped", (events.last()["kind"] as JsonPrimitive).content)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun `a frame stall becomes one frame_stall line with its fields`() {
        val dir = Files.createTempDirectory("telemetry-sink-test").toFile()
        try {
            val telemetry = telemetryForProcess(dir, 1)
            val monitor = PerformanceMonitor(telemetry = telemetry)
            monitor.setEnabled(true)
            val runId = monitor.state.value.runId
            monitor.recordFrameStall(
                FrameStallEvent(
                    gapMs = 300.0,
                    focusedBefore = true,
                    focusedAfter = false,
                    stack = listOf("frameA", "frameB"),
                    stackAtMs = 250.0,
                ),
                runId,
            )
            assertTrue(telemetry.flush(5000))

            val lines = readLines(File(File(dir, "telemetry-1"), "events.jsonl"))
            val frameStalls = lines.filter { (it["kind"] as JsonPrimitive).content == "frame_stall" }
            assertEquals(1, frameStalls.size)
            val line = frameStalls[0]
            assertEquals(300.0, (line["gapMs"] as JsonPrimitive).content.toDouble())
            assertEquals("true", (line["focusedBefore"] as JsonPrimitive).content)
            assertEquals("false", (line["focusedAfter"] as JsonPrimitive).content)
            val stack = line["stack"] as JsonArray
            assertEquals(2, stack.size)
            assertEquals(250.0, (line["stackAtMs"] as JsonPrimitive).content.toDouble())
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun `an unknown focus is written as JSON null, not false`() {
        val dir = Files.createTempDirectory("telemetry-sink-test").toFile()
        try {
            val telemetry = telemetryForProcess(dir, 1)
            val monitor = PerformanceMonitor(telemetry = telemetry)
            monitor.setEnabled(true)
            val runId = monitor.state.value.runId
            monitor.recordFrameStall(
                FrameStallEvent(
                    gapMs = 300.0,
                    focusedBefore = null,
                    focusedAfter = null,
                ),
                runId,
            )
            assertTrue(telemetry.flush(5000))

            val lines = readLines(File(File(dir, "telemetry-1"), "events.jsonl"))
            val frameStalls = lines.filter { (it["kind"] as JsonPrimitive).content == "frame_stall" }
            assertEquals(1, frameStalls.size)
            val line = frameStalls[0]
            assertEquals(JsonNull, line["focusedBefore"])
            assertFalse(line["focusedBefore"] is JsonPrimitive && (line["focusedBefore"] as JsonPrimitive).content == "false")
            assertEquals(JsonNull, line["focusedAfter"])
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun `a gap that was never captured writes an empty stack and null stackAtMs`() {
        val dir = Files.createTempDirectory("telemetry-sink-test").toFile()
        try {
            val telemetry = telemetryForProcess(dir, 1)
            val monitor = PerformanceMonitor(telemetry = telemetry)
            monitor.setEnabled(true)
            val runId = monitor.state.value.runId
            monitor.recordFrameStall(
                FrameStallEvent(
                    gapMs = 300.0,
                    focusedBefore = true,
                    focusedAfter = true,
                ),
                runId,
            )
            assertTrue(telemetry.flush(5000))

            val lines = readLines(File(File(dir, "telemetry-1"), "events.jsonl"))
            val frameStalls = lines.filter { (it["kind"] as JsonPrimitive).content == "frame_stall" }
            assertEquals(1, frameStalls.size)
            val line = frameStalls[0]
            assertEquals(0, (line["stack"] as JsonArray).size)
            assertEquals(JsonNull, line["stackAtMs"])
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun `a frame stall for a stopped run writes no frame_stall line`() {
        val dir = Files.createTempDirectory("telemetry-sink-test").toFile()
        try {
            val telemetry = telemetryForProcess(dir, 1)
            val monitor = PerformanceMonitor(telemetry = telemetry)
            monitor.setEnabled(true)
            val runId = monitor.state.value.runId
            monitor.recordFrameStall(
                FrameStallEvent(
                    gapMs = 300.0,
                    focusedBefore = true,
                    focusedAfter = true,
                ),
                runId + 1,
            )
            assertTrue(telemetry.flush(5000))

            val events = File(File(dir, "telemetry-1"), "events.jsonl")
            val kinds = if (events.exists()) readLines(events).map { (it["kind"] as JsonPrimitive).content } else emptyList()
            assertFalse(kinds.contains("frame_stall"))
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun `a frame stall writes the main stack and both thread names`() {
        val dir = Files.createTempDirectory("telemetry-sink-test").toFile()
        try {
            val telemetry = telemetryForProcess(dir, 1)
            val monitor = PerformanceMonitor(telemetry = telemetry)
            monitor.setEnabled(true)
            val runId = monitor.state.value.runId
            monitor.recordFrameStall(
                FrameStallEvent(
                    gapMs = 300.0,
                    focusedBefore = true,
                    focusedAfter = false,
                    stack = listOf("frameA"),
                    stackAtMs = 250.0,
                    mainStack = listOf("mainA", "mainB"),
                    stackThreadName = "frame",
                    mainStackThreadName = "main",
                ),
                runId,
            )
            assertTrue(telemetry.flush(5000))

            val lines = readLines(File(File(dir, "telemetry-1"), "events.jsonl"))
            val frameStalls = lines.filter { (it["kind"] as JsonPrimitive).content == "frame_stall" }
            assertEquals(1, frameStalls.size)
            val line = frameStalls[0]
            val mainStack = line["mainStack"] as JsonArray
            assertEquals(2, mainStack.size)
            assertEquals("frame", (line["stackThreadName"] as JsonPrimitive).content)
            assertEquals("main", (line["mainStackThreadName"] as JsonPrimitive).content)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun `a frame stall with no captured main stack writes an empty mainStack and null names`() {
        val dir = Files.createTempDirectory("telemetry-sink-test").toFile()
        try {
            val telemetry = telemetryForProcess(dir, 1)
            val monitor = PerformanceMonitor(telemetry = telemetry)
            monitor.setEnabled(true)
            val runId = monitor.state.value.runId
            monitor.recordFrameStall(
                FrameStallEvent(
                    gapMs = 300.0,
                    focusedBefore = true,
                    focusedAfter = true,
                ),
                runId,
            )
            assertTrue(telemetry.flush(5000))

            val lines = readLines(File(File(dir, "telemetry-1"), "events.jsonl"))
            val frameStalls = lines.filter { (it["kind"] as JsonPrimitive).content == "frame_stall" }
            assertEquals(1, frameStalls.size)
            val line = frameStalls[0]
            assertEquals(0, (line["mainStack"] as JsonArray).size)
            assertEquals(JsonNull, line["stackThreadName"])
            assertEquals(JsonNull, line["mainStackThreadName"])
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun `the frame_stall keys keep their order and the new keys come last`() {
        val dir = Files.createTempDirectory("telemetry-sink-test").toFile()
        try {
            val telemetry = telemetryForProcess(dir, 1)
            val monitor = PerformanceMonitor(telemetry = telemetry)
            monitor.setEnabled(true)
            val runId = monitor.state.value.runId
            monitor.recordFrameStall(
                FrameStallEvent(
                    gapMs = 300.0,
                    focusedBefore = true,
                    focusedAfter = false,
                    stack = listOf("frameA"),
                    stackAtMs = 250.0,
                    mainStack = listOf("mainA"),
                    stackThreadName = "frame",
                    mainStackThreadName = "main",
                ),
                runId,
            )
            assertTrue(telemetry.flush(5000))

            val lines = readLines(File(File(dir, "telemetry-1"), "events.jsonl"))
            val frameStalls = lines.filter { (it["kind"] as JsonPrimitive).content == "frame_stall" }
            assertEquals(1, frameStalls.size)
            val line = frameStalls[0]
            val FRAME_STALL_KEYS =
                listOf(
                    "gapMs",
                    "focusedBefore",
                    "focusedAfter",
                    "stack",
                    "stackAtMs",
                    "mainStack",
                    "stackThreadName",
                    "mainStackThreadName",
                )
            val keys = line.keys.filter { it in FRAME_STALL_KEYS }
            assertEquals(FRAME_STALL_KEYS, keys)
        } finally {
            dir.deleteRecursively()
        }
    }
}
