package warlockfe.warlock3.app

import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.runComposeUiTest
import warlockfe.warlock3.compose.ui.window.StreamProfileSnapshot
import warlockfe.warlock3.compose.ui.window.StreamProfiling
import warlockfe.warlock3.compose.ui.window.StreamStallEvent
import java.nio.file.Files
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class PerformanceMonitorTest {
    @AfterTest
    fun restoreProfiler() {
        StreamProfiling.enabled = false
        StreamProfiling.onReport = null
        StreamProfiling.onStall = null
    }

    private fun snapshot(
        tag: String = "main",
        ops: Int = 10,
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
    )

    private fun stall(label: String = "say") =
        StreamStallEvent(
            tag = "main",
            label = label,
            waitedMs = 22.5,
            queueDepth = 4,
            timestamp = "2026-11-26T00:00:01Z",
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
    }

    @Test
    fun `recordFrameNanos ignores non-positive deltas`() {
        val monitor = PerformanceMonitor()
        monitor.recordFrameNanos(0)
        monitor.recordFrameNanos(-5)
        assertEquals(0.0, monitor.state.value.fps)
        assertEquals(0.0, monitor.state.value.frameMaxMs)
    }

    @Test
    fun `recordFrameNanos derives fps and max frame from the window`() {
        val monitor = PerformanceMonitor()
        repeat(10) { monitor.recordFrameNanos(16_666_667) }
        assertEquals(60.0, monitor.state.value.fps, 0.1)
        assertEquals(16.666667, monitor.state.value.frameMaxMs, 0.01)
    }

    @Test
    fun `frame window drops samples older than the cap`() {
        val monitor = PerformanceMonitor()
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
        repeat(25) { monitor.recordStreamReport(snapshot(tag = "conn$it", ops = it)) }
        val reports = monitor.state.value.streamReports
        assertEquals(20, reports.size)
        assertEquals("conn5", reports.first().tag)
        assertEquals("conn24", reports.last().tag)
    }

    @Test
    fun `stalls keep only the newest 20`() {
        val monitor = PerformanceMonitor()
        repeat(25) { monitor.recordStall(stall(label = "op$it")) }
        val stalls = monitor.state.value.stalls
        assertEquals(20, stalls.size)
        assertEquals("op5", stalls.first().label)
        assertEquals("op24", stalls.last().label)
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
        monitor.recordStreamReport(snapshot(tag = "main", ops = 12))
        monitor.recordStall(stall())
        val report = monitor.formatReport()
        assertTrue(report.contains("Profiling: enabled"))
        assertTrue(report.contains("Latest: heap="))
        assertTrue(report.contains("Peak: heap="))
        assertTrue(report.contains("[main] 12 ops"))
        assertTrue(report.contains("'say' waited=22.5ms depth=4"))
    }

    @Test
    fun `reset clears every bounded buffer but keeps the enabled flag`() {
        val monitor = PerformanceMonitor()
        monitor.setEnabled(true)
        monitor.recordFrameNanos(16_000_000)
        monitor.recordStreamReport(snapshot())
        monitor.recordStall(stall())
        monitor.sample(1, 1, 1)

        monitor.reset()

        val state = monitor.state.value
        assertTrue(state.enabled)
        assertEquals(0.0, state.fps)
        assertEquals(0.0, state.frameMaxMs)
        assertTrue(state.streamReports.isEmpty())
        assertTrue(state.stalls.isEmpty())
        assertTrue(state.samples.isEmpty())
    }

    @Test
    fun `appendCsv creates a missing data directory`() {
        val monitor = PerformanceMonitor()
        // A fresh install can reach the sampler before its user-data directory exists.
        val dir = Files.createTempDirectory("perf-monitor-test")
        val file = dir.resolve("missing/nested/perf.csv").toFile()
        try {
            assertTrue(monitor.appendCsv(file, sampleWith()))
            assertTrue(monitor.appendCsv(file, sampleWith(fps = 30.0)))

            val lines = file.readLines()
            assertEquals(3, lines.size)
            assertEquals(monitor.csvHeader, lines[0])
            assertEquals(monitor.toCsvRow(sampleWith()), lines[1])
            assertTrue(lines[2].endsWith(",30.0,21.3"))
        } finally {
            dir.toFile().deleteRecursively()
        }
    }

    @Test
    fun `concurrent CSV writers create one header and keep every row`() {
        val monitor = PerformanceMonitor()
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
                        if (!monitor.appendCsv(file, sampleWith(frameMaxMs = writer.toDouble()))) {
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

    @OptIn(ExperimentalTestApi::class)
    @Test
    fun `frame samples continue after the window switches tabs`() =
        runComposeUiTest {
            // The collector awaits every frame by design; let the test drive them explicitly.
            mainClock.autoAdvance = false
            val monitor = PerformanceMonitor()
            val active = mutableIntStateOf(0)
            val profiling = mutableStateOf(true)
            setContent {
                // The window owns frame timing; only the selected tab is composed, as TabbedContent does.
                FrameTimingEffect(monitor, enabled = profiling.value)
                key(active.value) { BasicText("tab ${active.value}") }
            }
            repeat(3) { mainClock.advanceTimeByFrame() }
            waitForIdle()
            assertTrue(monitor.state.value.fps > 0)

            active.value = 1
            mainClock.advanceTimeByFrame() // apply the tab switch: the old tab's composition is gone
            waitForIdle()
            monitor.reset()
            assertEquals(0.0, monitor.state.value.fps)

            repeat(3) { mainClock.advanceTimeByFrame() }
            waitForIdle()
            assertTrue(monitor.state.value.fps > 0, "frame timing stopped when the tab changed")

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
            setContent { FrameTimingEffect(monitor, enabled = false) }
            repeat(3) { mainClock.advanceTimeByFrame() }
            waitForIdle()
            assertEquals(0.0, monitor.state.value.fps)
        }
}
