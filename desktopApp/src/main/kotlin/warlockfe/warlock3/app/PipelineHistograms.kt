package warlockfe.warlock3.app

import warlockfe.warlock3.compose.ui.window.StreamProfileSnapshot
import warlockfe.warlock3.wrayth.network.FeedProfileSnapshot

internal class PipelineHistograms(
    registry: MetricRegistry,
) {
    private val parseAvg = registry.histogram("feed.parseAvgMs")
    private val parseMax = registry.histogram("feed.parseMaxMs")
    private val dispatchAvg = registry.histogram("feed.dispatchAvgMs")
    private val dispatchMax = registry.histogram("feed.dispatchMaxMs")
    private val waitAvg = registry.histogram("stream.waitAvgMs")
    private val waitMax = registry.histogram("stream.waitMaxMs")
    private val execAvg = registry.histogram("stream.execAvgMs")
    private val execMax = registry.histogram("stream.execMaxMs")
    private val flushAvg = registry.histogram("stream.flushAvgMs")
    private val flushMax = registry.histogram("stream.flushMaxMs")
    private val peakDepth = registry.histogram("stream.peakDepth")
    private val feedLines = registry.counter("feed.lines")
    private val feedChars = registry.counter("feed.chars")
    private val feedEvents = registry.counter("feed.events")
    private val streamStalls = registry.counter("stream.stalls")
    private val feedStalls = registry.counter("feed.stalls")
    private val frameGapIdle = registry.counter("frame_gap_idle")

    fun onFeedReport(r: FeedProfileSnapshot) {
        parseAvg.record(r.avgParseUs / 1000.0)
        parseMax.record(r.maxParseMs)
        dispatchAvg.record(r.avgDispatchUs / 1000.0)
        dispatchMax.record(r.maxDispatchMs)
        feedLines.addAndGet(r.lines.toLong())
        feedChars.addAndGet(r.chars)
        feedEvents.addAndGet(r.events.toLong())
    }

    fun onStreamReport(r: StreamProfileSnapshot) {
        waitAvg.record(r.avgWaitMs)
        waitMax.record(r.maxWaitMs)
        execAvg.record(r.avgExecMs)
        execMax.record(r.maxExecMs)
        flushAvg.record(r.avgFlushMs)
        flushMax.record(r.maxFlushMs)
        peakDepth.record(r.peakDepth.toDouble())
    }

    fun onStreamStall() = streamStalls.incrementAndGet()

    fun onFeedStall() = feedStalls.incrementAndGet()

    fun onFrameGapIdle() = frameGapIdle.incrementAndGet()
}
