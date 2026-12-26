package warlockfe.warlock3.app

import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.runComposeUiTest
import co.touchlab.kermit.LogWriter
import co.touchlab.kermit.Logger
import co.touchlab.kermit.Severity
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import warlockfe.warlock3.compose.model.GameState
import warlockfe.warlock3.compose.ui.window.InteractionProfiling
import warlockfe.warlock3.compose.ui.window.InteractionSample
import warlockfe.warlock3.compose.ui.window.StreamProfileSnapshot
import warlockfe.warlock3.compose.ui.window.StreamProfiling
import warlockfe.warlock3.compose.ui.window.StreamStallEvent
import warlockfe.warlock3.compose.ui.window.StreamWorkQueue
import warlockfe.warlock3.compose.ui.window.WindowFrameTelemetry
import warlockfe.warlock3.wrayth.network.FeedProfileSnapshot
import warlockfe.warlock3.wrayth.network.FeedProfiling
import warlockfe.warlock3.wrayth.network.FeedStallEvent
import java.io.ByteArrayInputStream
import java.io.File
import java.nio.file.Files
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import java.util.zip.GZIPInputStream
import kotlin.concurrent.thread
import kotlin.coroutines.CoroutineContext
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.minutes

class PerformanceMonitorTest {
    @AfterTest
    fun restoreProfiler() {
        StreamProfiling.enabled = false
        StreamProfiling.onReport = null
        StreamProfiling.onStall = null
        FeedProfiling.enabled = false
        FeedProfiling.onReport = null
        FeedProfiling.onStall = null
        WindowFrameTelemetry.setEnabled(false)
        InteractionProfiling.enabled = false
        InteractionProfiling.onInteraction = null
    }

    private fun snapshot(
        tag: String = "main",
        ops: Int = 10,
        runId: Long,
        flushCount: Int = 0,
        avgFlushMs: Double = 0.0,
        maxFlushMs: Double = 0.0,
    ) = StreamProfileSnapshot(
        tag = tag,
        ops = ops,
        windowMs = 5_000,
        avgWaitMs = 0.5,
        maxWaitMs = 2.0,
        avgExecMs = 0.1,
        maxExecMs = 1.0,
        peakDepth = 3,
        topOps = "say x$ops",
        runId = runId,
        flushCount = flushCount,
        avgFlushMs = avgFlushMs,
        maxFlushMs = maxFlushMs,
    )

    private fun feedReport(
        tag: String = "main",
        lines: Int = 10,
        runId: Long = FeedProfiling.currentRunId(),
    ) = FeedProfileSnapshot(
        tag = tag,
        lines = lines,
        chars = 250L,
        events = 12,
        windowMs = 5_000,
        avgParseUs = 120.5,
        maxParseMs = 3.5,
        avgDispatchUs = 80.25,
        maxDispatchMs = 2.0,
        runId = runId,
    )

    private fun feedStall(
        stage: String = "parse",
        runId: Long = FeedProfiling.currentRunId(),
    ) = FeedStallEvent(
        tag = "main",
        stage = stage,
        durationMs = 22.5,
        detail = "chars=40 events=1",
        timestamp = "2026-11-26T00:00:02Z",
        runId = runId,
    )

    private fun frameStall(gapMs: Double = 300.0) = FrameStallEvent(gapMs = gapMs, focusedBefore = true, focusedAfter = false)

    private fun batchEvents(s: String) = (Json.parseToJsonElement(s).jsonObject["batch"] as JsonArray).map { it.jsonObject }

    private fun JsonObject.eventName() = getValue("event").jsonPrimitive.content

    private fun JsonObject.prop(name: String) = getValue("properties").jsonObject[name]!!.jsonPrimitive.content

    private class FakeMainThread(
        private val onSample: () -> Unit,
    ) : Thread("main") {
        override fun getStackTrace(): Array<StackTraceElement> {
            onSample()
            return arrayOf(StackTraceElement("fake.Main", "loop", null, -1))
        }
    }

    private class FrameStallSink : TelemetrySink {
        val events = mutableListOf<FrameStallEvent>()

        override fun frameStall(event: FrameStallEvent) {
            events += event
        }
    }

    private class IdleGapSink : TelemetrySink {
        var idle = 0

        override fun frameGapIdle() {
            idle++
        }
    }

    private class FakeCaptureSink(
        val captureResult: Boolean,
    ) : TelemetrySink {
        var captureCalls = 0

        override fun captureDiagnostics(): Boolean {
            captureCalls++
            return captureResult
        }
    }

    private fun stall(
        label: String = "say",
        runId: Long,
    ) = StreamStallEvent(
        tag = "main",
        label = label,
        waitedMs = 22.5,
        queueDepth = 4,
        timestamp = "2026-11-26T00:00:01Z",
        runId = runId,
    )

    private fun sampleWith(
        fps: Double = 59.94,
        frameMaxMs: Double = 21.25,
    ) = PerformanceSample(
        timestamp = "2026-11-26T00:00:00Z",
        windowCount = 2,
        tabCount = 5,
        connectedTabCount = 3,
        heapUsedMb = 120,
        heapCommittedMb = 256,
        heapMaxMb = 1024,
        nonHeapUsedMb = 64,
        threads = 42,
        gcCount = 7,
        gcDeltaCount = 2,
        gcDeltaTimeMs = 13,
        fps = fps,
        frameMaxMs = frameMaxMs,
    )

    @Test
    fun `setEnabled drives the profiler switch and published state`() {
        val monitor = PerformanceMonitor()
        assertFalse(monitor.state.value.enabled)
        assertFalse(StreamProfiling.enabled)

        monitor.setEnabled(true)
        assertTrue(monitor.state.value.enabled)
        assertTrue(StreamProfiling.enabled)

        monitor.setEnabled(false)
        assertFalse(monitor.state.value.enabled)
        assertFalse(StreamProfiling.enabled)
    }

    @Test
    fun `initialEnabled turns profiling on at construction`() {
        val monitor = PerformanceMonitor(initialEnabled = true)
        assertTrue(monitor.state.value.enabled)
        assertTrue(StreamProfiling.enabled)
        assertTrue(FeedProfiling.enabled, "the CLI path must instrument the feed as well as the stream queue")
    }

    @Test
    fun `initialEnabled baselines both GC intervals at construction`() {
        var totals = GcTotals(5, 50)
        val monitor = PerformanceMonitor(initialEnabled = true, gcReader = { totals })
        // The CLI path (`--profile`) must count collections since activation, like a dialog Start does.
        totals = GcTotals(8, 80)

        val manual = monitor.sample(0, 0, 0)
        assertEquals(GcTotals(3, 30), GcTotals(manual.gcDeltaCount, manual.gcDeltaTimeMs))

        // The CSV baseline was initialized from the same reading, not left to start at the next row.
        val csv = monitor.sample(0, 0, 0, advanceGcBaseline = true)
        assertEquals(GcTotals(3, 30), GcTotals(csv.gcDeltaCount, csv.gcDeltaTimeMs))
    }

    @Test
    fun `recordFrameNanos ignores non-positive deltas`() {
        val monitor = PerformanceMonitor()
        monitor.setEnabled(true)
        monitor.recordFrameNanos(16_666_667)
        val seededFps = monitor.state.value.fps
        val seededMax = monitor.state.value.frameMaxMs
        assertTrue(seededFps > 0)
        assertTrue(seededMax > 0)

        monitor.recordFrameNanos(0)
        monitor.recordFrameNanos(-5)
        assertEquals(seededFps, monitor.state.value.fps)
        assertEquals(seededMax, monitor.state.value.frameMaxMs)
    }

    @Test
    fun `recordFrameNanos derives fps and max frame from the window`() {
        val monitor = PerformanceMonitor()
        monitor.setEnabled(true)
        repeat(10) { monitor.recordFrameNanos(16_666_667) }
        assertEquals(60.0, monitor.state.value.fps, 0.1)
        assertEquals(16.666667, monitor.state.value.frameMaxMs, 0.01)
    }

    @Test
    fun `frame window drops samples older than the cap`() {
        val monitor = PerformanceMonitor()
        monitor.setEnabled(true)
        // One-second hitch, then exactly MAX_FRAMES normal frames, which must evict it.
        monitor.recordFrameNanos(1_000_000_000)
        assertEquals(1000.0, monitor.state.value.frameMaxMs, 0.01)
        repeat(120) { monitor.recordFrameNanos(16_666_667) }
        assertEquals(16.666667, monitor.state.value.frameMaxMs, 0.01)
        assertEquals(60.0, monitor.state.value.fps, 0.1)
    }

    @Test
    fun `stream reports keep only the newest 20`() {
        val monitor = PerformanceMonitor()
        monitor.setEnabled(true)
        val runId = monitor.state.value.runId
        repeat(25) { monitor.recordStreamReport(snapshot(tag = "conn$it", ops = it, runId = runId)) }
        val reports = monitor.state.value.streamReports
        assertEquals(20, reports.size)
        assertEquals("conn5", reports.first().tag)
        assertEquals("conn24", reports.last().tag)
    }

    @Test
    fun `stalls keep only the newest 20`() {
        val monitor = PerformanceMonitor()
        monitor.setEnabled(true)
        val runId = monitor.state.value.runId
        repeat(25) { monitor.recordStall(stall(label = "op$it", runId = runId)) }
        val stalls = monitor.state.value.stalls
        assertEquals(20, stalls.size)
        assertEquals("op5", stalls.first().label)
        assertEquals("op24", stalls.last().label)
    }

    @Test
    fun `feed reports keep only the newest 20`() {
        val monitor = PerformanceMonitor()
        monitor.setEnabled(true)
        repeat(25) { monitor.recordFeedReport(feedReport(tag = "conn$it", lines = it)) }
        val reports = monitor.state.value.feedReports
        assertEquals(20, reports.size)
        assertEquals("conn5", reports.first().tag)
        assertEquals("conn24", reports.last().tag)
    }

    @Test
    fun `feed stalls keep only the newest 20`() {
        val monitor = PerformanceMonitor()
        monitor.setEnabled(true)
        repeat(25) { monitor.recordFeedStall(feedStall(stage = "dispatch$it")) }
        val stalls = monitor.state.value.feedStalls
        assertEquals(20, stalls.size)
        assertEquals("dispatch5", stalls.first().stage)
        assertEquals("dispatch24", stalls.last().stage)
    }

    @Test
    fun `feed events are dropped while profiling is off`() {
        val monitor = PerformanceMonitor()
        monitor.recordFeedReport(feedReport())
        monitor.recordFeedStall(feedStall())
        assertTrue(
            monitor.state.value.feedReports
                .isEmpty(),
        )
        assertTrue(
            monitor.state.value.feedStalls
                .isEmpty(),
        )
    }

    @Test
    fun `feed events from a replaced run are dropped`() {
        val monitor = PerformanceMonitor()
        monitor.setEnabled(true)
        val staleRunId = FeedProfiling.currentRunId()
        // Stop and restart: the monitor now belongs to a new run, so the old payload must not land.
        monitor.setEnabled(false)
        monitor.setEnabled(true)
        monitor.recordFeedReport(feedReport(runId = staleRunId))
        monitor.recordFeedStall(feedStall(runId = staleRunId))
        assertTrue(
            monitor.state.value.feedReports
                .isEmpty(),
        )
        assertTrue(
            monitor.state.value.feedStalls
                .isEmpty(),
        )

        // The replacement run's own payload is still accepted.
        monitor.recordFeedReport(feedReport())
        monitor.recordFeedStall(feedStall())
        assertEquals(1, monitor.state.value.feedReports.size)
        assertEquals(1, monitor.state.value.feedStalls.size)
    }

    @Test
    fun `setEnabled drives the feed profiler switch`() {
        val monitor = PerformanceMonitor()
        monitor.setEnabled(true)
        assertTrue(FeedProfiling.enabled)
        monitor.setEnabled(false)
        assertFalse(FeedProfiling.enabled)
    }

    @Test
    fun `sample reads JVM counters and caps its history`() {
        val monitor = PerformanceMonitor()
        val sample = monitor.sample(windowCount = 2, tabCount = 3, connectedTabCount = 1)
        assertEquals(2, sample.windowCount)
        assertEquals(3, sample.tabCount)
        assertEquals(1, sample.connectedTabCount)
        assertTrue(sample.timestamp.isNotBlank())
        assertTrue(sample.threads > 0)
        assertTrue(sample.heapCommittedMb > 0)
        assertTrue(sample.gcCount >= 0)
        // The first manual sample opens its own interval, so no work has accrued in it yet.
        assertEquals(0, sample.gcDeltaCount)
        assertEquals(0, sample.gcDeltaTimeMs)
        assertEquals(listOf(sample), monitor.state.value.samples)

        repeat(70) { monitor.sample(0, 0, 0) }
        val samples = monitor.state.value.samples
        assertEquals(60, samples.size)
        assertEquals(0, samples.first().tabCount)
    }

    @Test
    fun `gcDelta reports the interval difference and floors undefined collectors`() {
        assertEquals(GcTotals(3, 120), gcDelta(GcTotals(2, 100), GcTotals(5, 220)))
        assertEquals(GcTotals(0, 0), gcDelta(GcTotals(5, 220), GcTotals(5, 220)))
        // A collector can report -1 when its count/time is undefined; that must not go backwards.
        assertEquals(GcTotals(0, 0), gcDelta(GcTotals(10, 100), GcTotals(0, 0)))
        assertEquals(GcTotals(2, 40), gcDelta(GcTotals(4, 80), GcTotals(6, 120)))
    }

    @Test
    fun `formatting renders the sample in the summary and CSV row`() {
        val monitor = PerformanceMonitor()
        val sample = sampleWith()
        val summary = monitor.formatSummary(sample)
        assertTrue(summary.contains("heap=120/256/1024MB"))
        assertTrue(summary.contains("nonHeap=64MB"))
        assertTrue(summary.contains("gc=7 (+2/13ms)"))
        assertTrue(summary.contains("threads=42"))
        assertTrue(summary.contains("windows=2 tabs=5 connected=3"))
        assertTrue(summary.contains("fps=59.9"))
        assertTrue(summary.contains("maxFrame=21.3ms"))

        assertEquals(
            "2026-11-26T00:00:00Z,2,5,3,120,256,1024,64,42,7,2,13,59.9,21.3",
            monitor.toCsvRow(sample),
        )
        assertEquals(monitor.csvHeader.split(",").size, monitor.toCsvRow(sample).split(",").size)
    }

    @Test
    fun `formatReport lists the latest sample, stream reports and stalls`() {
        val monitor = PerformanceMonitor()
        monitor.setEnabled(true)
        monitor.sample(1, 2, 1)
        val runId = monitor.state.value.runId
        monitor.recordStreamReport(snapshot(tag = "main", ops = 12, runId = runId, flushCount = 4, avgFlushMs = 0.6, maxFlushMs = 1.2))
        monitor.recordStall(stall(runId = runId))
        monitor.recordStall(stall(label = "flushAll", runId = runId))
        monitor.recordFeedReport(feedReport())
        monitor.recordFeedStall(feedStall())
        val report = monitor.formatReport()
        assertTrue(report.contains("Profiling: enabled"))
        assertTrue(report.contains("Latest: heap="))
        assertTrue(report.contains("Peak: heap="))
        assertTrue(report.contains("[main] 12 ops"))
        assertTrue(report.contains("flush 4 avg=0.6ms max=1.2ms"))
        assertTrue(report.contains("'say' waited=22.5ms depth=4"))
        // A flush stall's duration is publish time and its count is streams, not queue wait/depth.
        assertTrue(report.contains("'flushAll' flush=22.5ms streams=4"))
        assertTrue(report.contains("Feed / Parse reports (1) / stalls (1):"))
        assertTrue(report.contains("[main] 10 lines / 250 chars / 12 events in 5000ms"))
        assertTrue(report.contains("parse avg=120.5us max=3.5ms"))
        assertTrue(report.contains("dispatch avg=80.3us max=2.0ms"))
        assertTrue(report.contains("[main] parse 22.5ms chars=40 events=1"))
    }

    @Test
    fun `formatReport lists the frame stall with the top frames of both threads`() {
        val monitor = PerformanceMonitor()
        monitor.setEnabled(true)
        val runId = monitor.state.value.runId
        monitor.recordFrameStall(
            FrameStallEvent(
                gapMs = 300.0,
                focusedBefore = true,
                focusedAfter = false,
                stack = listOf("uiA", "uiB"),
                stackThreadName = "frame",
                mainStack = listOf("mainA"),
                mainStackThreadName = "main",
            ),
            runId,
        )
        val report = monitor.formatReport()
        assertTrue(report.contains("Frame stalls (1):"))
        assertTrue(report.contains("gap=300.0ms"))
        assertTrue(report.contains("[frame] uiA < uiB"))
        assertTrue(report.contains("[main] mainA"))
    }

    @Test
    fun `formatReport shows no frame stall lines when there are none`() {
        val monitor = PerformanceMonitor()
        val report = monitor.formatReport()
        assertTrue(report.contains("Frame stalls (0):"))
        assertFalse(report.contains("gap="))
    }

    @Test
    fun `reset clears every bounded buffer but keeps the enabled flag`() {
        val monitor = PerformanceMonitor()
        monitor.setEnabled(true)
        monitor.recordFrameNanos(16_000_000)
        val runId = monitor.state.value.runId
        monitor.recordStreamReport(snapshot(runId = runId))
        monitor.recordStall(stall(runId = runId))
        monitor.recordFeedReport(feedReport())
        monitor.recordFeedStall(feedStall())
        monitor.sample(1, 1, 1)

        monitor.reset()

        val state = monitor.state.value
        assertTrue(state.enabled)
        assertEquals(0.0, state.fps)
        assertEquals(0.0, state.frameMaxMs)
        assertTrue(state.streamReports.isEmpty())
        assertTrue(state.stalls.isEmpty())
        assertTrue(state.feedReports.isEmpty())
        assertTrue(state.feedStalls.isEmpty())
        assertTrue(state.samples.isEmpty())
    }

    @Test
    fun `sampleAndAppend creates a missing data directory`() {
        val monitor = PerformanceMonitor()
        monitor.setEnabled(true)
        // A fresh install can reach the sampler before its user-data directory exists.
        val dir = Files.createTempDirectory("perf-monitor-test")
        val file = dir.resolve("missing/nested/perf.csv").toFile()
        try {
            val runId = monitor.state.value.runId
            assertNotNull(monitor.sampleAndAppend(file, 1, 2, 0, runId))
            assertNotNull(monitor.sampleAndAppend(file, 1, 2, 0, runId))

            val lines = file.readLines()
            assertEquals(3, lines.size)
            assertEquals(monitor.csvHeader, lines[0])
            val columns = monitor.csvHeader.split(",").size
            lines.drop(1).forEach { row ->
                assertEquals(columns, row.split(",").size, row)
                assertEquals(listOf("1", "2", "0"), row.split(",").subList(1, 4))
            }
        } finally {
            dir.toFile().deleteRecursively()
        }
    }

    @Test
    fun `concurrent CSV writers create one header and keep every row`() {
        val monitor = PerformanceMonitor()
        monitor.setEnabled(true)
        val runId = monitor.state.value.runId
        val dir = Files.createTempDirectory("perf-csv-writers")
        val file = dir.resolve("perf.csv").toFile()
        val writers = 4
        val rowsPerWriter = 25
        val start = CountDownLatch(1)
        val done = CountDownLatch(writers)
        val failures = AtomicInteger()
        try {
            // A cancelled sampler can leave a blocking append running while a restart begins, so two
            // writers may race on a file neither has created yet. Every row must survive.
            repeat(writers) { writer ->
                thread {
                    start.await()
                    repeat(rowsPerWriter) {
                        if (monitor.sampleAndAppend(file, writer, 1, 0, runId)?.second != true) {
                            failures.incrementAndGet()
                        }
                    }
                    done.countDown()
                }
            }
            start.countDown()
            assertTrue(done.await(10, TimeUnit.SECONDS), "CSV writers did not finish")
            assertEquals(0, failures.get())

            val lines = file.readLines()
            assertEquals(writers * rowsPerWriter + 1, lines.size)
            assertEquals(1, lines.count { it == monitor.csvHeader })
        } finally {
            dir.toFile().deleteRecursively()
        }
    }

    @Test
    fun `CSV rows keep the order their samples were taken`() {
        val dir = Files.createTempDirectory("perf-csv-order")
        val file = dir.resolve("perf.csv").toFile()
        val firstHeld = CountDownLatch(1)
        val releaseFirst = CountDownLatch(1)
        val secondSampled = CountDownLatch(1)
        val firstSample = AtomicBoolean(true)
        val inHook = AtomicBoolean(true)
        var totals = 0L
        val monitor =
            PerformanceMonitor(
                gcReader = {
                    val value = ++totals
                    // Only the second sample can observe this: the first writer is parked between
                    // its sample and its append while the second writer is started.
                    if (!firstSample.compareAndSet(true, false)) secondSampled.countDown()
                    GcTotals(value, 0)
                },
                // The boundary that matters is after sampling: a writer waiting at the lock or
                // sampling outside it would reorder rows against the append.
                afterCsvSample = {
                    if (inHook.compareAndSet(true, false)) {
                        firstHeld.countDown()
                        releaseFirst.await()
                    }
                },
            )
        monitor.setEnabled(true)
        firstSample.set(true) // ignore setEnabled's baseline read
        val runId = monitor.state.value.runId
        val first = thread { monitor.sampleAndAppend(file, 1, 1, 0, runId) }
        try {
            assertTrue(firstHeld.await(5, TimeUnit.SECONDS), "first writer never reached the append boundary")
            val second = thread { monitor.sampleAndAppend(file, 2, 2, 0, runId) }
            try {
                // Sampling under the lock is what keeps rows ordered: while the first writer is
                // between its sample and append, the second cannot take a sample of its own.
                assertFalse(
                    secondSampled.await(250, TimeUnit.MILLISECONDS),
                    "the second writer sampled outside the CSV lock",
                )
            } finally {
                releaseFirst.countDown()
                second.join(5_000)
            }
        } finally {
            releaseFirst.countDown()
            first.join(5_000)
        }
        try {
            val lines = file.readLines()
            val gcColumn = lines.first().split(",").indexOf("gcCount")
            val counts = lines.drop(1).map { it.split(",")[gcColumn].toLong() }
            assertEquals(2, counts.size)
            assertEquals(counts.sorted(), counts)
        } finally {
            dir.toFile().deleteRecursively()
        }
    }

    @Test
    fun `a sampler stopped while waiting for the CSV lock takes no sample`() {
        val dir = Files.createTempDirectory("perf-csv-stopped")
        val file = dir.resolve("perf.csv").toFile()
        val held = CountDownLatch(1)
        val release = CountDownLatch(1)
        val done = CountDownLatch(1)
        val result = AtomicReference<Pair<PerformanceSample, Boolean>?>()
        var totals = 0L
        val monitor =
            PerformanceMonitor(
                gcReader = { GcTotals(++totals, 0) },
                beforeCsvLock = {
                    held.countDown()
                    release.await()
                },
            )
        monitor.setEnabled(true)
        val writer =
            thread {
                result.set(monitor.sampleAndAppend(file, 1, 1, 0, monitor.state.value.runId))
                done.countDown()
            }
        try {
            assertTrue(held.await(5, TimeUnit.SECONDS), "the sampler never reached the lock")
            monitor.setEnabled(false)
            release.countDown()
            assertTrue(done.await(5, TimeUnit.SECONDS), "the sampler did not finish")
            assertNull(result.get(), "a sampler from the stopped run published a sample")
            assertTrue(
                monitor.state.value.samples
                    .isEmpty(),
            )
            assertFalse(file.exists(), "a sampler from the stopped run appended a row")
        } finally {
            release.countDown()
            writer.join(5_000)
            dir.toFile().deleteRecursively()
        }
    }

    @Test
    fun `a sampler from a stopped run cannot publish after a restart`() {
        val dir = Files.createTempDirectory("perf-csv-restart")
        val file = dir.resolve("perf.csv").toFile()
        val held = CountDownLatch(1)
        val release = CountDownLatch(1)
        val done = CountDownLatch(1)
        val result = AtomicReference<Pair<PerformanceSample, Boolean>?>()
        var totals = 0L
        val monitor =
            PerformanceMonitor(
                gcReader = { GcTotals(++totals, 0) },
                beforeCsvLock = {
                    held.countDown()
                    release.await()
                },
            )
        monitor.setEnabled(true)
        val staleRun = monitor.state.value.runId
        val writer =
            thread {
                result.set(monitor.sampleAndAppend(file, 1, 1, 0, staleRun))
                done.countDown()
            }
        try {
            assertTrue(held.await(5, TimeUnit.SECONDS), "the sampler never reached the lock")
            monitor.setEnabled(false)
            monitor.setEnabled(true)
            val freshRun = monitor.state.value.runId
            assertTrue(freshRun != staleRun, "the restart reused the stopped run's identity")
            release.countDown()
            assertTrue(done.await(5, TimeUnit.SECONDS), "the sampler did not finish")
            assertNull(result.get(), "a sampler from the stopped run published after the restart")
            assertTrue(
                monitor.state.value.samples
                    .isEmpty(),
            )
            assertFalse(file.exists(), "a sampler from the stopped run appended after the restart")

            // The restarted run can still take and append its own sample.
            val fresh = monitor.sampleAndAppend(file, 1, 1, 0, freshRun)
            assertNotNull(fresh)
            assertEquals(listOf(monitor.csvHeader, monitor.toCsvRow(fresh.first)), file.readLines())
        } finally {
            release.countDown()
            writer.join(5_000)
            dir.toFile().deleteRecursively()
        }
    }

    @Test
    fun `a sampler parked after its CSV check cannot publish into a restarted run`() {
        val dir = Files.createTempDirectory("perf-csv-late-restart")
        val file = dir.resolve("perf.csv").toFile()
        val held = CountDownLatch(1)
        val release = CountDownLatch(1)
        val done = CountDownLatch(1)
        val result = AtomicReference<Pair<PerformanceSample, Boolean>?>()
        var totals = GcTotals(10, 0)
        val monitor =
            PerformanceMonitor(
                gcReader = { totals },
                // Parking here is the gap the run check must close: the writer has passed the CSV-side
                // run guard and holds the CSV lock, but has not yet committed under the monitor lock.
                // A guard only on the CSV side lets it through, so this test fails without the
                // revalidation inside sampleLocked.
                beforeSample = {
                    held.countDown()
                    release.await()
                },
            )
        monitor.setEnabled(true)
        val staleRun = monitor.state.value.runId
        val writer =
            thread {
                result.set(monitor.sampleAndAppend(file, 1, 1, 0, staleRun))
                done.countDown()
            }
        try {
            assertTrue(held.await(5, TimeUnit.SECONDS), "the sampler never reached the sample boundary")
            monitor.setEnabled(false)
            monitor.setEnabled(true)
            val freshRun = monitor.state.value.runId
            assertTrue(freshRun != staleRun, "the restart reused the stopped run's identity")
            totals = GcTotals(13, 0)
            release.countDown()
            assertTrue(done.await(5, TimeUnit.SECONDS), "the sampler did not finish")
            assertNull(result.get(), "a sampler from the stopped run published after the restart")
            assertTrue(
                monitor.state.value.samples
                    .isEmpty(),
                "a sampler from the stopped run was recorded",
            )
            assertFalse(file.exists(), "a sampler from the stopped run appended after the restart")

            // The restarted run's baseline still predates the stale sampler, so its interval includes it.
            val fresh = monitor.sampleAndAppend(file, 1, 1, 0, freshRun)
            assertNotNull(fresh)
            assertEquals(GcTotals(3, 0), GcTotals(fresh.first.gcDeltaCount, fresh.first.gcDeltaTimeMs))
        } finally {
            release.countDown()
            writer.join(5_000)
            dir.toFile().deleteRecursively()
        }
    }

    @Test
    fun `a sampler stopped between its sample and append writes no CSV row`() {
        val dir = Files.createTempDirectory("perf-csv-late-stop")
        val file = dir.resolve("perf.csv").toFile()
        val held = CountDownLatch(1)
        val release = CountDownLatch(1)
        val done = CountDownLatch(1)
        val result = AtomicReference<Pair<PerformanceSample, Boolean>?>()
        var totals = 0L
        val monitor =
            PerformanceMonitor(
                gcReader = { GcTotals(++totals, 0) },
                // Parking here leaves the gap admission must close: the sample is committed, the
                // writer has yet to append, and Stop can land before the row starts.
                afterCsvSample = {
                    held.countDown()
                    release.await()
                },
            )
        monitor.setEnabled(true)
        val writer =
            thread {
                result.set(monitor.sampleAndAppend(file, 1, 1, 0, monitor.state.value.runId))
                done.countDown()
            }
        try {
            assertTrue(held.await(5, TimeUnit.SECONDS), "the sampler never reached the append boundary")
            monitor.setEnabled(false)
            release.countDown()
            assertTrue(done.await(5, TimeUnit.SECONDS), "the sampler did not finish")
            assertNull(result.get(), "a sampler from the stopped run admitted its row")
            assertFalse(file.exists(), "a sampler stopped before its append wrote a CSV row")
        } finally {
            release.countDown()
            writer.join(5_000)
            dir.toFile().deleteRecursively()
        }
    }

    @Test
    fun `manual samples leave the CSV GC interval untouched`() {
        var totals = GcTotals(1, 10)
        val monitor = PerformanceMonitor(gcReader = { totals })
        monitor.setEnabled(true)
        totals = GcTotals(4, 40)

        val manual = monitor.sample(0, 0, 0)
        assertEquals(GcTotals(3, 30), GcTotals(manual.gcDeltaCount, manual.gcDeltaTimeMs))

        // The CSV row still reports everything since the previous row, not just what the manual sample left.
        totals = GcTotals(6, 70)
        val csv = monitor.sample(0, 0, 0, advanceGcBaseline = true)
        assertEquals(GcTotals(5, 60), GcTotals(csv.gcDeltaCount, csv.gcDeltaTimeMs))

        // Only a row that advanced the baseline shortens the next interval.
        totals = GcTotals(7, 80)
        val next = monitor.sample(0, 0, 0, advanceGcBaseline = true)
        assertEquals(GcTotals(1, 10), GcTotals(next.gcDeltaCount, next.gcDeltaTimeMs))
    }

    @Test
    fun `repeated manual samples only report work since the previous manual sample`() {
        var totals = GcTotals(10, 100)
        val monitor = PerformanceMonitor(gcReader = { totals })

        // Profiling was never started, so Sample now must not report the process's whole history.
        val first = monitor.sample(0, 0, 0)
        assertEquals(GcTotals(0, 0), GcTotals(first.gcDeltaCount, first.gcDeltaTimeMs))

        // With the counters unchanged, the next click reports no new GC work rather than the same
        // interval a second time.
        val second = monitor.sample(0, 0, 0)
        assertEquals(GcTotals(0, 0), GcTotals(second.gcDeltaCount, second.gcDeltaTimeMs))

        totals = GcTotals(12, 130)
        val third = monitor.sample(0, 0, 0)
        assertEquals(GcTotals(2, 30), GcTotals(third.gcDeltaCount, third.gcDeltaTimeMs))
    }

    @Test
    fun `events emitted while stopping are dropped`() {
        val monitor = PerformanceMonitor()
        monitor.setEnabled(true)
        val stoppedRun = monitor.state.value.runId
        val entered = CountDownLatch(2)
        val release = CountDownLatch(1)
        // Both callbacks stand in for the queue: its enabled check has already passed, and an
        // emission is paused inside the callback when Stop and Start begin.
        StreamProfiling.onStall = {
            entered.countDown()
            release.await()
            monitor.recordStall(it)
        }
        StreamProfiling.onReport = {
            entered.countDown()
            release.await()
            monitor.recordStreamReport(it)
        }
        val emitters =
            listOf(
                thread { StreamProfiling.onStall?.invoke(stall(runId = stoppedRun)) },
                thread { StreamProfiling.onReport?.invoke(snapshot(runId = stoppedRun)) },
            )
        try {
            assertTrue(entered.await(5, TimeUnit.SECONDS), "emissions did not reach their callbacks")
            // Restart before releasing both paused events: they name the stopped run, so neither may
            // reach the run that replaced it (removing either run check lets one through).
            monitor.setEnabled(false)
            monitor.setEnabled(true)
            val freshRun = monitor.state.value.runId
            assertTrue(freshRun != stoppedRun, "the restart reused the stopped run's identity")
            release.countDown()
            emitters.forEach { it.join(5_000) }
            assertTrue(
                monitor.state.value.stalls
                    .isEmpty(),
                "a stall from the stopped run was recorded after the restart",
            )
            assertTrue(
                monitor.state.value.streamReports
                    .isEmpty(),
                "a report from the stopped run was recorded after the restart",
            )

            // The restarted run still accepts events of its own.
            StreamProfiling.onStall?.invoke(stall(runId = freshRun))
            StreamProfiling.onReport?.invoke(snapshot(runId = freshRun))
            assertEquals(1, monitor.state.value.stalls.size)
            assertEquals(1, monitor.state.value.streamReports.size)
        } finally {
            release.countDown()
            emitters.forEach { it.join(5_000) }
        }
    }

    @Test
    fun `shutdown disables the monitor before disconnecting its callbacks`() {
        val monitor = PerformanceMonitor()
        monitor.setEnabled(true)
        val runId = monitor.state.value.runId
        val cleanups = mutableListOf<() -> Unit>()
        // Register through production's own wiring, so removing its teardown fails this test.
        registerPerformanceMonitor(monitor, cleanups)
        // Both feed callbacks must reach the monitor through that registration, not just be non-null.
        FeedProfiling.onStall!!.invoke(feedStall(runId = runId))
        FeedProfiling.onReport!!.invoke(feedReport(runId = runId))
        assertEquals(1, monitor.state.value.feedStalls.size, "the registered feed stall callback never reached the monitor")
        assertEquals(1, monitor.state.value.feedReports.size, "the registered feed report callback never reached the monitor")
        monitor.reset()
        val installedStall = StreamProfiling.onStall!!
        val installedReport = StreamProfiling.onReport!!
        val installedFeedStall = FeedProfiling.onStall!!
        val installedFeedReport = FeedProfiling.onReport!!
        val entered = CountDownLatch(4)
        val release = CountDownLatch(1)
        // Hold each registered callback at its entry until the cleanup has run.
        StreamProfiling.onStall = {
            entered.countDown()
            release.await()
            installedStall(it)
        }
        StreamProfiling.onReport = {
            entered.countDown()
            release.await()
            installedReport(it)
        }
        FeedProfiling.onStall = {
            entered.countDown()
            release.await()
            installedFeedStall(it)
        }
        FeedProfiling.onReport = {
            entered.countDown()
            release.await()
            installedFeedReport(it)
        }
        val emitters =
            listOf(
                thread { StreamProfiling.onStall?.invoke(stall(runId = runId)) },
                thread { StreamProfiling.onReport?.invoke(snapshot(runId = runId)) },
                thread { FeedProfiling.onStall?.invoke(feedStall(runId = runId)) },
                thread { FeedProfiling.onReport?.invoke(feedReport(runId = runId)) },
            )
        try {
            assertTrue(entered.await(5, TimeUnit.SECONDS), "emissions did not reach their callbacks")
            // Production teardown: disable the monitor (which invalidates the run under its own lock)
            // before the callbacks are disconnected, then let the in-flight emissions through.
            cleanups.forEach { it() }
            release.countDown()
            emitters.forEach { it.join(5_000) }
            assertTrue(
                monitor.state.value.stalls
                    .isEmpty(),
                "an in-flight stall committed after shutdown",
            )
            assertTrue(
                monitor.state.value.streamReports
                    .isEmpty(),
                "an in-flight report committed after shutdown",
            )
            assertTrue(
                monitor.state.value.feedStalls
                    .isEmpty(),
                "an in-flight feed stall committed after shutdown",
            )
            assertTrue(
                monitor.state.value.feedReports
                    .isEmpty(),
                "an in-flight feed report committed after shutdown",
            )
            assertNull(StreamProfiling.onStall, "production cleanup left the stall callback connected")
            assertNull(StreamProfiling.onReport, "production cleanup left the report callback connected")
            assertNull(FeedProfiling.onStall, "production cleanup left the feed stall callback connected")
            assertNull(FeedProfiling.onReport, "production cleanup left the feed report callback connected")
        } finally {
            release.countDown()
            emitters.forEach { it.join(5_000) }
        }
    }

    @Test
    fun `a stall the queue already checked is dropped once profiling restarts`() =
        runBlocking {
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            val queue = StreamWorkQueue(scope)
            val monitor = PerformanceMonitor()
            monitor.setEnabled(true)
            val entered = CountDownLatch(1)
            val release = CountDownLatch(1)
            // The queue has passed its own enabled check when it calls this; the emission is held
            // there until Stop has completed.
            StreamProfiling.onStall = { event ->
                entered.countDown()
                release.await()
                monitor.recordStall(event)
            }
            val started = CompletableDeferred<Unit>()
            val gate = CompletableDeferred<Unit>()
            try {
                queue.submit("blocker") {
                    started.complete(Unit)
                    gate.await()
                }
                started.await()
                queue.submit("queued") {}
                // Sits behind the blocker for longer than stallThreshold.
                delay(60)
                gate.complete(Unit)
                assertTrue(entered.await(5, TimeUnit.SECONDS), "the queued op never reported its stall")
                // Stop and restart before the emission is released: the event names the stopped run,
                // so the run that replaced it must drop it.
                monitor.setEnabled(false)
                monitor.setEnabled(true)
                val freshRun = monitor.state.value.runId
                release.countDown()
                queue.awaitFlushed()
                assertTrue(
                    monitor.state.value.stalls
                        .isEmpty(),
                    "a stall from the stopped run was recorded after the restart",
                )

                // The restarted run still accepts events of its own.
                StreamProfiling.onStall?.invoke(stall(runId = freshRun))
                assertEquals(1, monitor.state.value.stalls.size)
            } finally {
                release.countDown()
                scope.cancel()
            }
        }

    @OptIn(ExperimentalTestApi::class)
    @Test
    fun `production telemetry wiring records stall, periodic snapshot, and shutdown snapshot with local profiling off`() =
        runComposeUiTest {
            mainClock.autoAdvance = false
            val dir = Files.createTempDirectory("perf-monitor-test").toFile()
            val prefsStore = TelemetryPreferencesStore(dir)
            val batches = TelemetryBatchRingBuffer(File(dir, "batches"))
            val uploaded = mutableListOf<JsonObject>()
            val client =
                PostHogTelemetryClient(batches, { prefsStore.preferences.value }, "1.2.3", transport = { _, body ->
                    uploaded += batchEvents(String(GZIPInputStream(ByteArrayInputStream(body)).readAllBytes()))
                    true
                }, preferenceLock = prefsStore.lock, preferenceRevision = prefsStore::performanceConsentRevision)
            val telemetry = TelemetryServices(prefsStore, batches, client)
            val gc = AtomicReference(GcTotals(1, 100))
            // Keep the periodic health sample synchronous for the test clock; production samples on IO.
            val monitor = PerformanceMonitor(initialEnabled = false, gcReader = { gc.get() }, memoryDispatcher = Dispatchers.Unconfined)
            val cleanups = mutableListOf<() -> Unit>()
            val group = GameWindowGroup(1L, GameState()).apply { addTab(GameState(), select = false) }
            val windowGroups = mutableStateListOf(group)
            val sessionCounts = { windowGroups.size to windowGroups.sumOf { it.tabs.size } }
            registerTelemetryCleanups(telemetry, monitor, sessionCounts, cleanups) { true }
            val stallNanos = AtomicLong(0L)

            fun queued() = batchEvents(client.previewNextPayload()).map { it.eventName() }

            fun advance(ms: Long) = mainClock.advanceTimeBy(ms, ignoreFrameDuration = true).also { waitForIdle() }

            fun frames(n: Int) = repeat(n) { mainClock.advanceTimeByFrame() }.also { waitForIdle() }
            try {
                setContent {
                    TelemetrySessionEffects(telemetry, monitor, sessionCounts)
                    TabbedContent(
                        group.activeTab,
                        group::viewModelStoreOwner,
                        performanceMonitor = monitor,
                        frameTimingEnabled = rememberFrameTimingEnabled(monitor, windowGroups, group),
                        stallClockNanos = { stallNanos.get() },
                    ) { BasicText("tab") }
                }
                waitForIdle()
                assertFalse(monitor.state.value.frameTimingEnabled)
                prefsStore.update { it.copy(performanceMetrics = true) }
                waitForIdle()
                assertEquals(false to true, monitor.state.value.enabled to monitor.state.value.frameTimingEnabled)
                frames(3)
                stallNanos.set(300_000_000L)
                frames(1)
                assertEquals(0, monitor.state.value.frameStalls.size)
                assertEquals(listOf("ui_stall"), queued())
                gc.set(GcTotals(2, 130))
                monitor.reset()
                gc.set(GcTotals(3, 170))
                frames(3)
                val intervalMs = 15.minutes.inWholeMilliseconds
                advance(intervalMs - mainClock.currentTime - 1L)
                assertEquals(listOf("ui_stall"), queued())
                advance(1L)
                val periodic = batchEvents(client.previewNextPayload())
                assertEquals(listOf("ui_stall", "session_health"), periodic.map { it.eventName() })
                assertTrue(periodic[1].prop("fps").toDouble() > 0)
                assertEquals(
                    Triple("70", "1", "2"),
                    periodic[1].let { Triple(it.prop("gc_delta_time_ms"), it.prop("window_count"), it.prop("tab_count")) },
                )
                advance(intervalMs - 1L)
                assertEquals(listOf("ui_stall", "session_health"), queued())
                gc.set(GcTotals(4, 195))
                advance(1L)
                val twoHealth = listOf("ui_stall", "session_health", "session_health")
                assertEquals(twoHealth, queued())
                gc.set(GcTotals(5, 220))
                cleanups.forEach { it() }
                assertEquals(twoHealth + "session_health", uploaded.map { it.eventName() })
                assertEquals("25" to "2", uploaded.last().prop("gc_delta_time_ms") to uploaded.last().prop("tab_count"))
            } finally {
                applyTelemetryPreferences(TelemetryPreferences(), client, monitor)
                runCatching { client.shutdown() }
                dir.deleteRecursively()
            }
        }

    @OptIn(ExperimentalTestApi::class)
    @Test
    fun `window content keeps frame timing running across a tab switch`() =
        runComposeUiTest {
            // The collector awaits every frame by design; let the test drive them explicitly.
            mainClock.autoAdvance = false
            val monitor = PerformanceMonitor()
            monitor.setEnabled(true)
            val first = GameState()
            val second = GameState()
            val group = GameWindowGroup(1L, first).apply { addTab(second, select = false) }
            val profiling = mutableStateOf(true)
            val samples = mutableListOf<InteractionSample>()
            InteractionProfiling.enabled = true
            InteractionProfiling.onInteraction = { samples += it }
            setContent {
                // Production's own window content: frame timing beside the keyed tab host.
                TabbedContent(
                    group.activeTab,
                    group::viewModelStoreOwner,
                    group::dockHost,
                    group::tabMount,
                    group::tabUnmount,
                    performanceMonitor = monitor,
                    frameTimingEnabled = profiling.value,
                    tabCount = group.tabs.size,
                ) { tab -> BasicText("tab ${tab === first}") }
            }
            repeat(3) { mainClock.advanceTimeByFrame() }
            waitForIdle()
            assertTrue(monitor.state.value.fps > 0)

            // Reset, switch, and advance exactly the switch frame. A collector that lived inside the
            // selected tab restarts with it and records nothing until the next frame.
            monitor.reset()
            group.selectTab(second)
            mainClock.advanceTimeByFrame()
            waitForIdle()
            assertTrue(monitor.state.value.fps > 0, "frame timing restarted with the selected tab")
            assertEquals(listOf(InteractionProfiling.TAB_SWITCH to 2), samples.map { it.name to it.itemCount })

            // Leave no collector running: the test's coroutine scope must still drain.
            profiling.value = false
            mainClock.advanceTimeByFrame()
            waitForIdle()
        }

    @OptIn(ExperimentalTestApi::class)
    @Test
    fun `frame timing installs no callback while profiling is off`() =
        runComposeUiTest {
            val monitor = PerformanceMonitor()
            val group = GameWindowGroup(2L, GameState())
            val frameRequests = AtomicInteger()
            setContent {
                TabbedContent(
                    group.activeTab,
                    group::viewModelStoreOwner,
                    performanceMonitor = monitor,
                    frameTimingEnabled = false,
                    awaitFrameNanos = {
                        frameRequests.incrementAndGet()
                        withFrameNanos { it }
                    },
                ) { BasicText("tab") }
            }
            repeat(3) { mainClock.advanceTimeByFrame() }
            waitForIdle()
            assertEquals(0.0, monitor.state.value.fps)
            // The monitor discarding measurements would not prove the effect stayed out of the frame clock.
            assertEquals(0, frameRequests.get())
        }

    @Test
    fun `a pending frame from a stopped run is not recorded`() {
        val monitor = PerformanceMonitor()
        monitor.setEnabled(true)
        val stoppedRun = monitor.state.value.runId
        monitor.recordFrameNanos(16_666_667, stoppedRun)
        monitor.setEnabled(false)
        monitor.setEnabled(true)

        // The frame that was awaiting when profiling restarted carries the stopped run's identity.
        monitor.recordFrameNanos(1_000_000_000, stoppedRun)
        assertEquals(16.666667, monitor.state.value.frameMaxMs, 0.01)
    }

    @OptIn(ExperimentalTestApi::class)
    @Test
    fun `a frame that straddles a Stop and Start is credited to neither run`() =
        runComposeUiTest {
            mainClock.autoAdvance = false
            val monitor = PerformanceMonitor()
            monitor.setEnabled(true)
            setContent { FrameTimingEffect(monitor, true) }
            repeat(3) { mainClock.advanceTimeByFrame() }
            waitForIdle()
            assertTrue(monitor.state.value.fps > 0)

            // Quick Stop/Start between frames: recomposition only ever sees enabled, but the run changed.
            monitor.reset()
            monitor.setEnabled(false)
            monitor.setEnabled(true)
            // The restarted effect's first frame only establishes its baseline; the frame awaiting in
            // the old run must not be recorded into the new one. Advance in two steps so the frame
            // after the boundary is not also due within the same advance.
            mainClock.advanceTimeBy(15)
            mainClock.advanceTimeBy(2)
            waitForIdle()
            assertEquals(0.0, monitor.state.value.fps, "a frame from the old run was credited to the new one")

            // ...but the restarted collector must still record. The restarted effect's first fresh
            // frame is its baseline, so advance two of them and assert the observed interval lands.
            mainClock.advanceTimeBy(16)
            mainClock.advanceTimeBy(16)
            waitForIdle()
            assertTrue(monitor.state.value.fps > 0.0, "frame collection did not resume after the restart")
            assertEquals(16.0, monitor.state.value.frameMaxMs, 0.01)
        }

    @OptIn(ExperimentalTestApi::class)
    @Test
    fun `stopping profiling suppresses frames while the parent still reports enabled`() =
        runComposeUiTest {
            mainClock.autoAdvance = false
            val monitor = PerformanceMonitor()
            monitor.setEnabled(true)
            val frameRequests = AtomicInteger()
            setContent {
                FrameTimingEffect(monitor, true, awaitFrameNanos = {
                    frameRequests.incrementAndGet()
                    withFrameNanos { it }
                })
            }
            repeat(3) { mainClock.advanceTimeByFrame() }
            waitForIdle()
            assertTrue(monitor.state.value.fps > 0)
            assertTrue(frameRequests.get() > 0)

            // Stop reaches the monitor before the parent recomposes, so its flag still says enabled.
            monitor.setEnabled(false)
            monitor.reset()
            mainClock.advanceTimeBy(16)
            mainClock.advanceTimeBy(16)
            waitForIdle()
            assertEquals(0.0, monitor.state.value.fps, "a frame was collected after Stop")
            assertEquals(0.0, monitor.state.value.frameMaxMs, 0.0)

            // The effect must leave the frame clock itself: no later request may be made at all.
            val settledRequests = frameRequests.get()
            repeat(3) { mainClock.advanceTimeByFrame() }
            waitForIdle()
            assertEquals(settledRequests, frameRequests.get(), "the stopped effect kept requesting frames")
        }

    @OptIn(ExperimentalTestApi::class)
    @Test
    fun `a frame gap of 300 ms becomes one frame stall for the run`() =
        runComposeUiTest {
            mainClock.autoAdvance = false
            val monitor = PerformanceMonitor()
            monitor.setEnabled(true)
            val stallNanos = AtomicLong(0L)
            var focusedSeen: Boolean? = null
            setContent {
                focusedSeen = LocalWindowInfo.current.isWindowFocused
                FrameTimingEffect(monitor, true, stallClockNanos = { stallNanos.get() })
            }
            repeat(2) { mainClock.advanceTimeByFrame() }
            waitForIdle()
            stallNanos.set(300_000_000L)
            mainClock.advanceTimeByFrame()
            waitForIdle()
            assertEquals(1, monitor.state.value.frameStalls.size)
            val stall = monitor.state.value.frameStalls[0]
            assertEquals(300.0, stall.gapMs, 0.01)
            assertEquals(focusedSeen, stall.focusedBefore)
            assertEquals(focusedSeen, stall.focusedAfter)
        }

    @OptIn(ExperimentalTestApi::class)
    @Test
    fun `the frame stall carries the main thread stack from the effect`() =
        runComposeUiTest {
            mainClock.autoAdvance = false
            val monitor = PerformanceMonitor()
            monitor.setEnabled(true)
            val stallNanos = AtomicLong(0L)
            val sampled = CountDownLatch(1)
            val main = FakeMainThread { sampled.countDown() }
            setContent {
                FrameTimingEffect(monitor, true, stallClockNanos = { stallNanos.get() }, mainThread = { main })
            }
            repeat(2) { mainClock.advanceTimeByFrame() }
            waitForIdle()
            stallNanos.set(300_000_000L)
            assertTrue(sampled.await(5, TimeUnit.SECONDS))
            mainClock.advanceTimeByFrame()
            waitForIdle()
            assertEquals(1, monitor.state.value.frameStalls.size)
            assertEquals(
                listOf("fake.Main.loop"),
                monitor.state.value.frameStalls[0]
                    .mainStack,
            )
            assertEquals(
                "main",
                monitor.state.value.frameStalls[0]
                    .mainStackThreadName,
            )
        }

    @OptIn(ExperimentalTestApi::class)
    @Test
    fun `a missing main thread leaves the effect's frame stall mainStack empty`() =
        runComposeUiTest {
            mainClock.autoAdvance = false
            val monitor = PerformanceMonitor()
            monitor.setEnabled(true)
            val stallNanos = AtomicLong(0L)
            setContent {
                FrameTimingEffect(monitor, true, stallClockNanos = { stallNanos.get() }, mainThread = { null })
            }
            repeat(2) { mainClock.advanceTimeByFrame() }
            waitForIdle()
            stallNanos.set(300_000_000L)
            Thread.sleep(200)
            mainClock.advanceTimeByFrame()
            waitForIdle()
            assertEquals(1, monitor.state.value.frameStalls.size)
            assertTrue(
                monitor.state.value.frameStalls[0]
                    .mainStack
                    .isEmpty(),
            )
            assertNull(
                monitor.state.value.frameStalls[0]
                    .mainStackThreadName,
            )
        }

    @OptIn(ExperimentalTestApi::class)
    @Test
    fun `a frame gap of 249 ms produces no frame stall`() =
        runComposeUiTest {
            mainClock.autoAdvance = false
            val monitor = PerformanceMonitor()
            monitor.setEnabled(true)
            val stallNanos = AtomicLong(0L)
            setContent {
                FrameTimingEffect(monitor, true, stallClockNanos = { stallNanos.get() })
            }
            repeat(2) { mainClock.advanceTimeByFrame() }
            waitForIdle()
            stallNanos.set(249_000_000L)
            mainClock.advanceTimeByFrame()
            waitForIdle()
            assertTrue(
                monitor.state.value.frameStalls
                    .isEmpty(),
            )
        }

    @OptIn(ExperimentalTestApi::class)
    @Test
    fun `frame timing with a frame gap still records the frame interval`() =
        runComposeUiTest {
            mainClock.autoAdvance = false
            val monitor = PerformanceMonitor()
            monitor.setEnabled(true)
            val stallNanos = AtomicLong(0L)
            setContent {
                FrameTimingEffect(monitor, true, awaitFrameNanos = {
                    withFrameNanos { }
                    stallNanos.get()
                }, stallClockNanos = { stallNanos.get() })
            }
            repeat(2) { mainClock.advanceTimeByFrame() }
            waitForIdle()
            stallNanos.set(300_000_000L)
            mainClock.advanceTimeByFrame()
            waitForIdle()
            assertEquals(300.0, monitor.state.value.frameMaxMs, 0.01)
        }

    @OptIn(ExperimentalTestApi::class)
    @Test
    fun `the watchdog captures the UI stack during a long gap`() =
        runComposeUiTest {
            mainClock.autoAdvance = false
            val monitor = PerformanceMonitor()
            monitor.setEnabled(true)
            val stallNanos = AtomicLong(0L)
            val clockReads = AtomicInteger()
            val requests = AtomicInteger()
            setContent {
                FrameTimingEffect(
                    monitor,
                    true,
                    awaitFrameNanos = {
                        requests.incrementAndGet()
                        withFrameNanos { it }
                    },
                    stallClockNanos = {
                        clockReads.incrementAndGet()
                        stallNanos.get()
                    },
                )
            }
            repeat(2) { mainClock.advanceTimeByFrame() }
            waitForIdle()
            stallNanos.set(300_000_000L)
            val readsBefore = clockReads.get()
            val requestsBefore = requests.get()
            val deadline = System.currentTimeMillis() + 5_000
            while (clockReads.get() < readsBefore + 2 && System.currentTimeMillis() < deadline) {
                Thread.sleep(10)
            }
            // The watchdog never requests a frame: it only reads the clock and the UI stack.
            assertEquals(requestsBefore, requests.get())
            mainClock.advanceTimeByFrame()
            waitForIdle()
            assertEquals(1, monitor.state.value.frameStalls.size)
            val stall = monitor.state.value.frameStalls[0]
            assertTrue(stall.stack.isNotEmpty(), "the watchdog captured no UI stack")
            assertNotNull(stall.stackAtMs, "the watchdog captured no stack timestamp")
        }

    @OptIn(ExperimentalTestApi::class)
    @Test
    fun `the watchdog never requests a frame`() =
        runComposeUiTest {
            mainClock.autoAdvance = false
            val monitor = PerformanceMonitor()
            monitor.setEnabled(true)
            val stallNanos = AtomicLong(0L)
            val clockReads = AtomicInteger()
            val requests = AtomicInteger()
            setContent {
                FrameTimingEffect(
                    monitor,
                    true,
                    awaitFrameNanos = {
                        requests.incrementAndGet()
                        withFrameNanos { it }
                    },
                    stallClockNanos = {
                        clockReads.incrementAndGet()
                        stallNanos.get()
                    },
                )
            }
            repeat(2) { mainClock.advanceTimeByFrame() }
            waitForIdle()
            stallNanos.set(300_000_000L)
            val readsBefore = clockReads.get()
            val requestsBefore = requests.get()
            val deadline = System.currentTimeMillis() + 5_000
            while (clockReads.get() < readsBefore + 2 && System.currentTimeMillis() < deadline) {
                Thread.sleep(10)
            }
            assertEquals(requestsBefore, requests.get())
        }

    @OptIn(ExperimentalTestApi::class)
    @Test
    fun `the watchdog stops once profiling is off`() =
        runComposeUiTest {
            mainClock.autoAdvance = false
            val monitor = PerformanceMonitor()
            monitor.setEnabled(true)
            val stallNanos = AtomicLong(0L)
            val clockReads = AtomicInteger()
            setContent {
                FrameTimingEffect(
                    monitor,
                    true,
                    stallClockNanos = {
                        clockReads.incrementAndGet()
                        stallNanos.get()
                    },
                )
            }
            repeat(2) { mainClock.advanceTimeByFrame() }
            waitForIdle()
            stallNanos.set(300_000_000L)
            val deadline = System.currentTimeMillis() + 5_000
            val readsAtSetup = clockReads.get()
            while (clockReads.get() < readsAtSetup + 2 && System.currentTimeMillis() < deadline) {
                Thread.sleep(10)
            }

            monitor.setEnabled(false)
            mainClock.advanceTimeBy(16)
            waitForIdle()
            val reads = clockReads.get()
            Thread.sleep(300)
            assertEquals(reads, clockReads.get(), "the watchdog kept polling after profiling stopped")
        }

    @OptIn(ExperimentalTestApi::class)
    @Test
    fun `a gap below the threshold captures no stack`() =
        runComposeUiTest {
            mainClock.autoAdvance = false
            val monitor = PerformanceMonitor()
            monitor.setEnabled(true)
            val stallNanos = AtomicLong(0L)
            val clockReads = AtomicInteger()
            setContent {
                FrameTimingEffect(
                    monitor,
                    true,
                    stallClockNanos = {
                        clockReads.incrementAndGet()
                        stallNanos.get()
                    },
                )
            }
            repeat(2) { mainClock.advanceTimeByFrame() }
            waitForIdle()
            stallNanos.set(249_000_000L)
            val deadline = System.currentTimeMillis() + 5_000
            val readsAtSetup = clockReads.get()
            while (clockReads.get() < readsAtSetup + 2 && System.currentTimeMillis() < deadline) {
                Thread.sleep(10)
            }
            mainClock.advanceTimeByFrame()
            waitForIdle()
            assertTrue(
                monitor.state.value.frameStalls
                    .isEmpty(),
                "a gap below the threshold recorded a stall with no stack",
            )
        }

    @Test
    fun `a Stop landing after the IO sample suppresses the sampler log line`() {
        val dir = Files.createTempDirectory("perf-sampler-log-stop")
        val file = dir.resolve("perf.csv").toFile()
        val perfLines = AtomicInteger()
        val savedWriters = Logger.config.logWriterList
        val caller = ManualDispatcher()
        val io = ManualDispatcher()
        var result: Boolean? = null
        try {
            Logger.setLogWriters(
                object : LogWriter() {
                    override fun log(
                        severity: Severity,
                        message: String,
                        tag: String,
                        throwable: Throwable?,
                    ) {
                        if (tag == "Perf") perfLines.incrementAndGet()
                    }
                },
            )
            val monitor = PerformanceMonitor()
            monitor.setEnabled(true)
            val run = monitor.state.value.runId
            // A scope of its own: the resumption must stay parked until this test releases it, so it
            // cannot be a child of a runBlocking that would wait for it.
            val scope = CoroutineScope(caller + SupervisorJob())
            try {
                scope.launch {
                    result =
                        sampleAndLogPerformance(
                            monitor = monitor,
                            perfLogFile = file,
                            perfLogger = Logger.withTag("Perf"),
                            perfRun = run,
                            windows = 1,
                            tabs = 1,
                            connected = 0,
                            ioDispatcher = io,
                        )
                }
                // Run the coroutine up to its IO suspension, then complete the IO sample exactly.
                caller.runNext()
                io.runNext()
                // Stop commits after the sample finished but before its continuation runs on the caller.
                monitor.setEnabled(false)
                caller.runNext()
            } finally {
                scope.cancel()
            }
            assertEquals(false, result, "the sampler logged for a run that had already stopped")
            assertEquals(0, perfLines.get(), "a stopped run still published its summary")

            // A fresh run still publishes, so the silence above came from the run check, not a dead logger.
            val freshCaller = ManualDispatcher()
            val freshIo = ManualDispatcher()
            var freshResult: Boolean? = null
            monitor.setEnabled(true)
            val freshRun = monitor.state.value.runId
            val freshScope = CoroutineScope(freshCaller + SupervisorJob())
            try {
                freshScope.launch {
                    freshResult =
                        sampleAndLogPerformance(
                            monitor = monitor,
                            perfLogFile = file,
                            perfLogger = Logger.withTag("Perf"),
                            perfRun = freshRun,
                            windows = 1,
                            tabs = 1,
                            connected = 0,
                            ioDispatcher = freshIo,
                        )
                }
                freshCaller.runNext()
                freshIo.runNext()
                freshCaller.runNext()
            } finally {
                freshScope.cancel()
            }
            assertEquals(true, freshResult, "the fresh run did not sample and log")
            assertEquals(1, perfLines.get(), "the fresh run did not publish its summary")
        } finally {
            Logger.setLogWriters(savedWriters)
            dir.toFile().deleteRecursively()
        }
    }

    @Test
    fun `recordFrameStall keeps the event for the current run`() {
        val monitor = PerformanceMonitor()
        monitor.setEnabled(true)
        val event = frameStall()
        monitor.recordFrameStall(event)
        assertEquals(listOf(event), monitor.state.value.frameStalls)
    }

    @Test
    fun `recordFrameStall forwards the kept event to telemetry`() {
        val sink = FrameStallSink()
        val monitor = PerformanceMonitor(telemetry = sink)
        monitor.setEnabled(true)
        monitor.recordFrameStall(frameStall())
        assertEquals(1, sink.events.size)
    }

    @Test
    fun `recordFrameStall drops an event from a stopped run`() {
        val sink = FrameStallSink()
        val monitor = PerformanceMonitor(telemetry = sink)
        monitor.setEnabled(true)
        val old = monitor.state.value.runId
        monitor.setEnabled(false)
        monitor.setEnabled(true)
        monitor.recordFrameStall(frameStall(), old)
        assertTrue(
            monitor.state.value.frameStalls
                .isEmpty(),
        )
        assertTrue(sink.events.isEmpty())
    }

    @Test
    fun `recordFrameStall drops an event while profiling is off`() {
        val monitor = PerformanceMonitor()
        monitor.recordFrameStall(frameStall())
        assertTrue(
            monitor.state.value.frameStalls
                .isEmpty(),
        )
    }

    @Test
    fun `an idle gap reaches telemetry while profiling is on`() {
        val sink = IdleGapSink()
        val monitor = PerformanceMonitor(initialEnabled = true, telemetry = sink)
        monitor.recordIdleGap()
        assertEquals(1, sink.idle)
    }

    @Test
    fun `an idle gap is dropped while profiling is off`() {
        val sink = IdleGapSink()
        val monitor = PerformanceMonitor(initialEnabled = false, telemetry = sink)
        monitor.recordIdleGap()
        assertEquals(0, sink.idle)
    }

    @Test
    fun `an idle gap from an earlier run is dropped`() {
        val sink = IdleGapSink()
        val monitor = PerformanceMonitor(initialEnabled = true, telemetry = sink)
        monitor.recordIdleGap(monitor.state.value.runId + 1)
        assertEquals(0, sink.idle)
    }

    @Test
    fun `two idle gaps reach telemetry twice`() {
        val sink = IdleGapSink()
        val monitor = PerformanceMonitor(initialEnabled = true, telemetry = sink)
        monitor.recordIdleGap()
        monitor.recordIdleGap()
        assertEquals(2, sink.idle)
    }

    @Test
    fun `recordFrameStall keeps at most 50 events and drops the oldest`() {
        val monitor = PerformanceMonitor()
        monitor.setEnabled(true)
        repeat(51) { monitor.recordFrameStall(frameStall(gapMs = it + 1.0)) }
        val stalls = monitor.state.value.frameStalls
        assertEquals(50, stalls.size)
        assertEquals(2.0, stalls.first().gapMs)
    }

    @Test
    fun `reset clears recorded frame stalls`() {
        val monitor = PerformanceMonitor()
        monitor.setEnabled(true)
        monitor.recordFrameStall(frameStall(300.0))
        monitor.recordFrameStall(frameStall(400.0))
        monitor.reset()
        assertTrue(
            monitor.state.value.frameStalls
                .isEmpty(),
        )
        monitor.recordFrameStall(frameStall(500.0))
        assertEquals(1, monitor.state.value.frameStalls.size)
        assertEquals(
            500.0,
            monitor.state.value.frameStalls
                .single()
                .gapMs,
        )
    }

    @Test
    fun `captureDiagnostics asks the sink when profiling is on`() {
        val sink = FakeCaptureSink(true)
        val monitor = PerformanceMonitor(telemetry = sink)
        monitor.setEnabled(true)
        assertTrue(monitor.captureDiagnostics())
        assertEquals(1, sink.captureCalls)
    }

    @Test
    fun `captureDiagnostics does nothing when profiling is off`() {
        val sink = FakeCaptureSink(true)
        val monitor = PerformanceMonitor(telemetry = sink)
        assertFalse(monitor.captureDiagnostics())
        assertEquals(0, sink.captureCalls)
    }

    @Test
    fun `captureDiagnostics returns false when the sink does not capture`() {
        val sink = FakeCaptureSink(false)
        val monitor = PerformanceMonitor(telemetry = sink)
        monitor.setEnabled(true)
        assertFalse(monitor.captureDiagnostics())
        assertEquals(1, sink.captureCalls)
    }

    @Test
    fun `dialog wires Capture diagnostics to the monitor hook`() {
        // Whitespace-tolerant so both the multi-line and one-line button forms match.
        val source = File("src/main/kotlin/warlockfe/warlock3/app/PerformanceDialog.kt").readText()
        val wiring = Regex("""WarlockButton\(\{\s*monitor\.captureDiagnostics\(\)\s*\},\s*"Capture diagnostics"\)""")
        assertTrue(
            wiring.containsMatchIn(source),
            "PerformanceDialog must wire the Capture diagnostics button to monitor.captureDiagnostics()",
        )
        assertTrue(
            !Regex("""captureDiagnostics\(\)\s*;?\s*Unit""").containsMatchIn(source),
            "The Capture diagnostics lambda must not end in a bare Unit",
        )
    }
}

/**
 * Runs only the work it is handed when the test pumps it, so a resumption can be parked between a
 * child dispatcher finishing and the caller continuing.
 */
private class ManualDispatcher : CoroutineDispatcher() {
    private val queue = LinkedBlockingQueue<Runnable>()

    override fun dispatch(
        context: CoroutineContext,
        block: Runnable,
    ) {
        queue.add(block)
    }

    fun runNext() {
        val next = queue.poll(5, TimeUnit.SECONDS) ?: error("nothing was dispatched")
        next.run()
    }
}
