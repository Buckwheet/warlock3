package warlockfe.warlock3.app

import warlockfe.warlock3.compose.ui.window.StreamProfileSnapshot
import warlockfe.warlock3.wrayth.network.FeedProfileSnapshot
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue
import java.nio.file.Files

class PipelineHistogramsTest {
    private fun feed(
        avgParseUs: Double = 0.0,
        maxParseMs: Double = 0.0,
        avgDispatchUs: Double = 0.0,
        maxDispatchMs: Double = 0.0,
        lines: Int = 0,
        chars: Long = 0L,
        events: Int = 0,
    ) = FeedProfileSnapshot(
        tag = "feed",
        lines = lines,
        chars = chars,
        events = events,
        windowMs = 1000L,
        avgParseUs = avgParseUs,
        maxParseMs = maxParseMs,
        avgDispatchUs = avgDispatchUs,
        maxDispatchMs = maxDispatchMs,
    )

    private fun stream(
        avgWaitMs: Double = 0.0,
        maxWaitMs: Double = 0.0,
        avgExecMs: Double = 0.0,
        maxExecMs: Double = 0.0,
        peakDepth: Int = 0,
        avgFlushMs: Double = 0.0,
        maxFlushMs: Double = 0.0,
    ) = StreamProfileSnapshot(
        tag = "stream",
        ops = 1,
        windowMs = 1000L,
        avgWaitMs = avgWaitMs,
        maxWaitMs = maxWaitMs,
        avgExecMs = avgExecMs,
        maxExecMs = maxExecMs,
        peakDepth = peakDepth,
        topOps = "",
        avgFlushMs = avgFlushMs,
        maxFlushMs = maxFlushMs,
    )

    @Test
    fun `a feed report records its parse average in ms`() {
        val reg = MetricRegistry()
        PipelineHistograms(reg).onFeedReport(feed(avgParseUs = 500.0))
        val s = reg.histogram("feed.parseAvgMs").drain()
        assertEquals(1L, s.count)
        assertEquals(0.5, s.max!!, 1e-9)
    }

    @Test
    fun `the feed parse maximum is recorded in ms, not us`() {
        val reg = MetricRegistry()
        PipelineHistograms(reg).onFeedReport(feed(maxParseMs = 2.0))
        val s = reg.histogram("feed.parseMaxMs").drain()
        assertTrue(s.max!! <= 10.0, "parse max recorded in wrong units: ${s.max}")
    }

    @Test
    fun `stream and feed stalls increment their counters`() {
        val reg = MetricRegistry()
        val p = PipelineHistograms(reg)
        p.onStreamStall()
        p.onFeedStall()
        assertEquals(1L, reg.counter("stream.stalls").get())
        assertEquals(1L, reg.counter("feed.stalls").get())
    }

    @Test
    fun `feed lines chars and events accumulate as counters`() {
        val reg = MetricRegistry()
        val p = PipelineHistograms(reg)
        p.onFeedReport(feed(lines = 3, chars = 100L, events = 2))
        p.onFeedReport(feed(lines = 4, chars = 150L, events = 5))
        assertEquals(7L, reg.counter("feed.lines").get())
        assertEquals(250L, reg.counter("feed.chars").get())
        assertEquals(7L, reg.counter("feed.events").get())
    }

    @Test
    fun `an interval with no report drains with count 0 and null percentiles`() {
        val reg = MetricRegistry()
        PipelineHistograms(reg)
        val s = reg.histogram("stream.waitAvgMs").drain()
        assertEquals(0L, s.count)
        assertNull(s.p50)
        assertNull(s.p95)
        assertNull(s.p99)
    }

    @Test
    fun `an idle frame gap increments frame_gap_idle`() {
        val reg = MetricRegistry()
        val p = PipelineHistograms(reg)
        p.onFrameGapIdle()
        p.onFrameGapIdle()
        assertEquals(2L, reg.counter("frame_gap_idle").get())
    }

    @Test
    fun `the sink forwards an idle gap to the registry`() {
        val reg = MetricRegistry()
        val dir = Files.createTempDirectory("idle-gap-test").toFile()
        try {
            RecorderSink(TelemetryRecorder(dir, pid = 1, registry = reg), PipelineHistograms(reg)).frameGapIdle()
            assertEquals(1L, reg.counter("frame_gap_idle").get())
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun `an idle frame gap touches no stall counter`() {
        val reg = MetricRegistry()
        val p = PipelineHistograms(reg)
        p.onFrameGapIdle()
        assertEquals(0L, reg.counter("stream.stalls").get())
        assertEquals(0L, reg.counter("feed.stalls").get())
    }

    @Test
    fun `a fresh registry has no idle gaps`() {
        val reg = MetricRegistry()
        assertEquals(0L, reg.counter("frame_gap_idle").get())
    }

    @Test
    fun `a sink without a pipeline ignores an idle gap`() {
        val reg = MetricRegistry()
        val dir = Files.createTempDirectory("idle-gap-test").toFile()
        try {
            RecorderSink(TelemetryRecorder(dir, pid = 1, registry = reg), null).frameGapIdle()
            assertEquals(0L, reg.counter("frame_gap_idle").get())
        } finally {
            dir.deleteRecursively()
        }
    }
}
