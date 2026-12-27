package warlockfe.warlock3.compose.ui.window

import co.touchlab.kermit.LogWriter
import co.touchlab.kermit.Logger
import co.touchlab.kermit.Severity
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestCoroutineScheduler
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds

class StreamProfilingTest {
    private companion object {
        // Size probes from the same knobs kotlinx.coroutines uses for its dispatchers.
        val defaultPoolSize: Int =
            (
                System.getProperty("kotlinx.coroutines.scheduler.core.pool.size")?.toIntOrNull()
                    ?: Runtime.getRuntime().availableProcessors()
            ).coerceAtLeast(2)

        // Dispatchers.IO reads this once, when it is first touched, so derive the probe size the same
        // way rather than mutating the property from a companion init.
        val ioPoolSize: Int =
            (
                System.getProperty("kotlinx.coroutines.io.parallelism")?.toIntOrNull()
                    ?: maxOf(64, Runtime.getRuntime().availableProcessors())
            ).coerceAtLeast(1)
    }

    @BeforeTest
    fun enableProfiling() {
        StreamProfiling.enabled = true
    }

    @AfterTest
    fun restoreProfiling() {
        StreamProfiling.enabled = false
        StreamProfiling.onReport = null
        StreamProfiling.onStall = null
        StreamDiagnostics.enabled = false
        StreamDiagnostics.onStreamParseSpike = null
        StreamDiagnostics.onStreamQueueBacklog = null
    }

    @Test
    fun `stall and window report reach the callbacks while enabled`() =
        runBlocking {
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            val queue = StreamWorkQueue(scope)
            val queuedStall = CompletableDeferred<StreamStallEvent>()
            val firstReport = CompletableDeferred<StreamProfileSnapshot>()
            StreamProfiling.onStall = { if (it.label == "queued") queuedStall.complete(it) }
            StreamProfiling.onReport = { firstReport.complete(it) }
            val started = CompletableDeferred<Unit>()
            val gate = CompletableDeferred<Unit>()
            try {
                queue.submit("blocker") {
                    started.complete(Unit)
                    gate.await()
                }
                started.await()
                // Sits in the channel behind the blocker for longer than stallThreshold, so it is a stall.
                queue.submit("queued") {}
                delay(60)
                gate.complete(Unit)
                queue.awaitFlushed()
                // Telemetry is published off the consumer. Await this exact payload: a stall from
                // the blocker would otherwise satisfy a generic drain wait before it arrives.
                val stall = withTimeout(5_000) { queuedStall.await() }
                assertTrue(
                    stall.waitedMs >= StreamProfiling.stallThreshold.inWholeMilliseconds,
                    "waited ${stall.waitedMs}ms should reach the 15ms threshold",
                )
                assertTrue(stall.queueDepth >= 0)
                assertTrue(stall.timestamp.isNotBlank())
                assertEquals(StreamProfiling.currentSession().runId, stall.runId)

                // Cross one report window; the next op emits the window the queue accumulated.
                delay(StreamProfiling.reportInterval.inWholeMilliseconds + 100)
                queue.submit("after-window") {}
                val snapshot = withTimeout(5_000) { firstReport.await() }
                assertEquals(queue.tag, snapshot.tag)
                assertEquals(StreamProfiling.currentSession().runId, snapshot.runId)
                assertTrue(snapshot.ops >= 4, "expected the whole window, saw ${snapshot.ops} ops")
                assertTrue(
                    snapshot.windowMs >= StreamProfiling.reportInterval.inWholeMilliseconds,
                    "window was only ${snapshot.windowMs}ms",
                )
                assertTrue(snapshot.topOps.contains("after-window"))
            } finally {
                scope.cancel()
            }
        }

    @Test
    fun `a first op that outlasts the report interval reports when it completes`() =
        runBlocking {
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            val queue = StreamWorkQueue(scope)
            val ops = AtomicInteger()
            val firstReport = CompletableDeferred<StreamProfileSnapshot>()
            StreamProfiling.onReport = { firstReport.complete(it) }
            try {
                // Nothing else is ever submitted: the window must open before this op, not after it.
                queue.submit("slow-first") {
                    ops.incrementAndGet()
                    delay(StreamProfiling.reportInterval + 100.milliseconds)
                }
                val snapshot = withTimeout(10_000) { firstReport.await() }
                assertEquals(1, ops.get(), "a second op ran before the first report")
                assertEquals(1, snapshot.ops)
                assertTrue(snapshot.topOps.contains("slow-first"), "unexpected breakdown: ${snapshot.topOps}")
                assertTrue(
                    snapshot.windowMs >= StreamProfiling.reportInterval.inWholeMilliseconds,
                    "the window only covered ${snapshot.windowMs}ms",
                )
            } finally {
                scope.cancel()
            }
        }

    @Test
    fun `a window expiring with output to flush publishes the flush it waits for`() =
        runBlocking {
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            val queue = StreamWorkQueue(scope)
            // Capture the first report unconditionally: dropping a premature one would only surface
            // the missing flush as a timeout instead of failing on the count it actually reported.
            val report = CompletableDeferred<StreamProfileSnapshot>()
            StreamProfiling.onReport = { report.complete(it) }
            try {
                // Nothing is submitted after this op: the window may only close from the flush that
                // follows it, and that flush must land in the same window as the op that scheduled it.
                queue.submit("slow-with-flush") {
                    queue.scheduleFlush { }
                    delay(StreamProfiling.reportInterval + 100.milliseconds)
                }
                val snapshot = withTimeout(10_000) { report.await() }
                assertEquals(1, snapshot.flushCount, "the final flush was left out of its window")
                assertTrue(snapshot.ops >= 1, "the op that scheduled the flush was not counted: ${snapshot.ops}")
                assertTrue(snapshot.topOps.contains("slow-with-flush"), "unexpected breakdown: ${snapshot.topOps}")
            } finally {
                scope.cancel()
            }
        }

    @Test
    fun `disabled profiling invokes neither callback`() =
        runBlocking {
            StreamProfiling.enabled = false
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            val queue = StreamWorkQueue(scope)
            val stallCalls = AtomicInteger()
            val reportCalls = AtomicInteger()
            StreamProfiling.onStall = { stallCalls.incrementAndGet() }
            StreamProfiling.onReport = { reportCalls.incrementAndGet() }
            val started = CompletableDeferred<Unit>()
            val gate = CompletableDeferred<Unit>()
            try {
                queue.submit("blocker") {
                    started.complete(Unit)
                    gate.await()
                }
                started.await()
                queue.submit("queued") {}
                // Long enough to be a stall if the instrumentation were installed.
                delay(60)
                gate.complete(Unit)
                queue.awaitFlushed()
                // Past a report window as well: with profiling off nothing tracks the window.
                delay(StreamProfiling.reportInterval.inWholeMilliseconds + 100)
                queue.submit("after-window") {}
                queue.awaitFlushed()

                assertEquals(0, stallCalls.get())
                assertEquals(0, reportCalls.get())
            } finally {
                scope.cancel()
            }
        }

    @Test
    fun `disabling while ops are queued suppresses their later stalls and reports`() =
        runBlocking {
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            val queue = StreamWorkQueue(scope)
            val stallCalls = AtomicInteger()
            val reportCalls = AtomicInteger()
            StreamProfiling.onStall = { stallCalls.incrementAndGet() }
            StreamProfiling.onReport = { reportCalls.incrementAndGet() }
            val started = CompletableDeferred<Unit>()
            val gate = CompletableDeferred<Unit>()
            try {
                queue.submit("blocker") {
                    started.complete(Unit)
                    gate.await()
                }
                started.await()
                // Admitted while profiling is on, so it is wrapped; it runs only after Stop.
                queue.submit("queued") {}
                // Past both the stall threshold and the report window before profiling is stopped.
                delay(StreamProfiling.reportInterval.inWholeMilliseconds + 100)
                StreamProfiling.enabled = false
                gate.complete(Unit)
                queue.awaitFlushed()

                assertEquals(0, stallCalls.get(), "a stall was published after Stop profiling")
                assertEquals(0, reportCalls.get(), "a report was published after Stop profiling")
            } finally {
                scope.cancel()
            }
        }

    @Test
    fun `an op admitted before a restart neither logs a stall nor resets the fresh window`() =
        runBlocking {
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            val pauseNext = AtomicBoolean(false)
            val held = CountDownLatch(1)
            val release = CountDownLatch(1)
            val queue =
                StreamWorkQueue(
                    scope,
                    beforeSend = {
                        if (pauseNext.compareAndSet(true, false)) {
                            held.countDown()
                            release.await()
                        }
                    },
                )
            val staleStalls = AtomicInteger()
            val reports = Collections.synchronizedList(mutableListOf<StreamProfileSnapshot>())
            val afterWindow = CompletableDeferred<StreamProfileSnapshot>()
            val refreshedStall = CompletableDeferred<StreamStallEvent>()
            StreamProfiling.onStall = {
                if (it.label == "stale-op") staleStalls.incrementAndGet()
                if (it.label == "refresher") refreshedStall.complete(it)
            }
            StreamProfiling.onReport = {
                reports += it
                if (it.topOps.contains("after-window")) afterWindow.complete(it)
            }
            val stallLogs = Collections.synchronizedList(mutableListOf<String>())
            val savedWriters = Logger.config.logWriterList
            val scopeJob = scope.coroutineContext[Job]!!
            Logger.setLogWriters(
                object : LogWriter() {
                    override fun log(
                        severity: Severity,
                        message: String,
                        tag: String,
                        throwable: Throwable?,
                    ) {
                        if (tag == "StreamWorkQueue" && message.contains("STALL")) stallLogs += message
                    }
                },
            )
            val runs = AtomicInteger()
            val started = CompletableDeferred<Unit>()
            val gate = CompletableDeferred<Unit>()
            try {
                queue.submit("blocker") {
                    started.complete(Unit)
                    gate.await()
                }
                started.await()
                // The stale producer captures the current run, then is held before it can enqueue.
                pauseNext.set(true)
                val stale = thread { runBlocking { queue.submit("stale-op") { runs.incrementAndGet() } } }
                assertTrue(held.await(5, TimeUnit.SECONDS), "the stale producer never reached its hold")

                // Restart while the stale producer is held: its op now belongs to a stopped run.
                StreamProfiling.enabled = false
                StreamProfiling.enabled = true
                queue.submit("fresh-op") { runs.incrementAndGet() }
                gate.complete(Unit)
                // Let the restarted run open its window, then wait past the report interval.
                queue.awaitFlushed()
                delay(StreamProfiling.reportInterval.inWholeMilliseconds + 100)

                // The stale op reaches the consumer only after the fresh window has been open a while.
                release.countDown()
                stale.join(5_000)
                queue.submit("after-window") {}
                queue.awaitFlushed()

                assertEquals(2, runs.get(), "the stale op must still run")
                // Only the run that admitted the op may feed the stats; otherwise the stale op would
                // have reset the fresh window above and suppressed this report.
                val snapshot = withTimeout(5_000) { afterWindow.await() }
                assertTrue(!snapshot.topOps.contains("stale-op"), "a stale op fed the fresh window: ${snapshot.topOps}")
                assertTrue(!snapshot.topOps.contains("blocker"), "a stopped run's op fed the fresh window")

                // Reports have priority over op stalls, so awaiting the report does not prove the
                // stale op's telemetry was handled. Queue a distinct fresh op-wait stall behind it:
                // op stalls drain FIFO, so its callback proves anything the stale op emitted first
                // was already handled when the absence checks below run.
                val refreshStarted = CompletableDeferred<Unit>()
                val refreshGate = CompletableDeferred<Unit>()
                queue.submit("refresher-blocker") {
                    refreshStarted.complete(Unit)
                    refreshGate.await()
                }
                refreshStarted.await()
                queue.submit("refresher") {}
                delay(60)
                refreshGate.complete(Unit)
                queue.awaitFlushed()
                val refreshed = withTimeout(5_000) { refreshedStall.await() }
                assertEquals("refresher", refreshed.label)
                assertEquals(StreamProfiling.currentSession().runId, refreshed.runId)
                assertEquals(0, staleStalls.get(), "a stall from the stopped run was published")
                val recordedStallLogs = synchronized(stallLogs) { stallLogs.toList() }
                assertTrue(
                    recordedStallLogs.none { it.contains("stale-op") },
                    "a stale op logged a STALL: $recordedStallLogs",
                )
            } finally {
                release.countDown()
                gate.complete(Unit)
                try {
                    scope.cancel()
                    withTimeout(5_000) { scopeJob.join() }
                } finally {
                    Logger.setLogWriters(savedWriters)
                }
            }
        }

    @Test
    fun `Stop while a summary or stall is being logged suppresses its callback`() =
        runBlocking {
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            val queue = StreamWorkQueue(scope)
            val stallRunIds = Collections.synchronizedList(mutableListOf<Long>())
            val reportRunIds = Collections.synchronizedList(mutableListOf<Long>())
            val freshStall = CompletableDeferred<StreamStallEvent>()
            val freshReport = CompletableDeferred<StreamProfileSnapshot>()
            StreamProfiling.onStall = {
                stallRunIds += it.runId
                if (it.label == "fresh-stall") freshStall.complete(it)
            }
            StreamProfiling.onReport = {
                reportRunIds += it.runId
                if (it.topOps.contains("fresh-report")) freshReport.complete(it)
            }
            val holdStallLine = AtomicBoolean(true)
            val holdReportLine = AtomicBoolean(true)
            val stallLogging = CountDownLatch(1)
            val releaseStall = CountDownLatch(1)
            val reportLogging = CountDownLatch(1)
            val releaseReport = CountDownLatch(1)
            val savedWriters = Logger.config.logWriterList
            Logger.setLogWriters(
                object : LogWriter() {
                    override fun log(
                        severity: Severity,
                        message: String,
                        tag: String,
                        throwable: Throwable?,
                    ) {
                        if (tag != "StreamWorkQueue") return
                        when {
                            // Hold only the first line of each kind: later fresh lines must not park too.
                            message.contains("STALL") && holdStallLine.compareAndSet(true, false) -> {
                                stallLogging.countDown()
                                releaseStall.await()
                            }

                            " ops in " in message && holdReportLine.compareAndSet(true, false) -> {
                                reportLogging.countDown()
                                releaseReport.await()
                            }
                        }
                    }
                },
            )
            val started = CompletableDeferred<Unit>()
            val gate = CompletableDeferred<Unit>()
            try {
                queue.submit("blocker") {
                    started.complete(Unit)
                    gate.await()
                }
                started.await()
                queue.submit("queued") {}
                delay(60)
                gate.complete(Unit)
                assertTrue(stallLogging.await(5, TimeUnit.SECONDS), "the stall never reached the log writer")
                // Stop and immediately restart while the line is being written. The op belongs to
                // the old run, so neither its stall nor its window may reach the callbacks.
                val stoppedStallRunId = StreamProfiling.currentSession().runId
                StreamProfiling.enabled = false
                StreamProfiling.enabled = true
                releaseStall.countDown()
                queue.awaitFlushed()

                // Queue a fresh, identifiable stall in the restarted run. Op stalls drain FIFO, so
                // awaiting its callback proves anything the stopped run emitted first was handled.
                val freshBlockerStarted = CompletableDeferred<Unit>()
                val freshBlockerGate = CompletableDeferred<Unit>()
                queue.submit("fresh-blocker") {
                    freshBlockerStarted.complete(Unit)
                    freshBlockerGate.await()
                }
                freshBlockerStarted.await()
                queue.submit("fresh-stall") {}
                delay(60)
                freshBlockerGate.complete(Unit)
                queue.awaitFlushed()
                val stall = withTimeout(5_000) { freshStall.await() }
                assertEquals("fresh-stall", stall.label)
                assertEquals(StreamProfiling.currentSession().runId, stall.runId)
                val recordedStallRunIds = synchronized(stallRunIds) { stallRunIds.toList() }
                assertEquals(
                    0,
                    recordedStallRunIds.count { it == stoppedStallRunId },
                    "a stall from the stopped run was published: $recordedStallRunIds",
                )

                // Give the new run a window of its own, then stop while its report line is written.
                queue.submit("warmup") {}
                delay(StreamProfiling.reportInterval.inWholeMilliseconds + 100)
                queue.submit("report") {}
                assertTrue(reportLogging.await(5, TimeUnit.SECONDS), "the report never reached the log writer")
                val stoppedReportRunId = StreamProfiling.currentSession().runId
                StreamProfiling.enabled = false
                releaseReport.countDown()
                queue.awaitFlushed()

                // Re-enable and produce a fresh, identifiable report. Reports drain FIFO, so awaiting
                // its callback proves the stopped run's report was already handled (and suppressed).
                StreamProfiling.enabled = true
                queue.submit("fresh-warmup") {}
                queue.awaitFlushed()
                delay(StreamProfiling.reportInterval.inWholeMilliseconds + 100)
                queue.submit("fresh-report") {}
                val report = withTimeout(5_000) { freshReport.await() }
                assertEquals(StreamProfiling.currentSession().runId, report.runId)
                val recordedReportRunIds = synchronized(reportRunIds) { reportRunIds.toList() }
                assertEquals(
                    0,
                    recordedReportRunIds.count { it == stoppedReportRunId },
                    "a report from the stopped run was published: $recordedReportRunIds",
                )
            } finally {
                // Release both parked log lines, then stop the scope and wait for it before restoring
                // the global writers, so no in-flight write can reach the restored writers.
                releaseStall.countDown()
                releaseReport.countDown()
                try {
                    scope.cancel()
                    withTimeout(5_000) { scope.coroutineContext[Job]!!.join() }
                } finally {
                    Logger.setLogWriters(savedWriters)
                }
            }
        }

    @Test
    fun `a restart while a flush stall logs keeps only the fresh stall`() =
        runBlocking {
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            val queue = StreamWorkQueue(scope)
            val stalls = Collections.synchronizedList(mutableListOf<StreamStallEvent>())
            val freshFlush = CompletableDeferred<StreamStallEvent>()
            StreamProfiling.onStall = {
                stalls += it
                // Identify the fresh flush by what it flushed, not by its run: a stale flush that was
                // wrongly tagged with the current run must not be able to satisfy this wait.
                if (it.label == "flushAll" && it.queueDepth == 2) {
                    freshFlush.complete(it)
                }
            }
            val holdNext = AtomicBoolean(true)
            val flushLogging = CountDownLatch(1)
            val releaseFlush = CountDownLatch(1)
            val savedWriters = Logger.config.logWriterList
            val scopeJob = scope.coroutineContext[Job]!!
            Logger.setLogWriters(
                object : LogWriter() {
                    override fun log(
                        severity: Severity,
                        message: String,
                        tag: String,
                        throwable: Throwable?,
                    ) {
                        if (tag == "StreamWorkQueue" &&
                            message.contains("STALL: flushAll") &&
                            holdNext.compareAndSet(true, false)
                        ) {
                            flushLogging.countDown()
                            releaseFlush.await()
                        }
                    }
                },
            )
            val slowFlush = 60L
            try {
                queue.submit("first") { queue.scheduleFlush { Thread.sleep(slowFlush) } }
                assertTrue(flushLogging.await(5, TimeUnit.SECONDS), "the flush stall never reached the log writer")
                // Stop and restart while the stale stall is still being written to the log.
                StreamProfiling.enabled = false
                StreamProfiling.enabled = true
                releaseFlush.countDown()
                queue.awaitFlushed()

                // The restarted run flushes two distinct streams, so its stall carries a stream count
                // the replaced run's single-stream flush cannot. Awaiting that exact payload proves
                // the stale stall was already handled (and suppressed) before the checks below run.
                queue.submit("second") { repeat(2) { queue.scheduleFlush { Thread.sleep(slowFlush) } } }
                queue.awaitFlushed()
                val fresh = withTimeout(5_000) { freshFlush.await() }
                assertEquals("flushAll", fresh.label)
                assertEquals(
                    StreamProfiling.currentSession().runId,
                    fresh.runId,
                    "the fresh flush stall came from the replaced run: $fresh",
                )
                assertTrue(
                    fresh.waitedMs >= StreamProfiling.stallThreshold.inWholeMilliseconds,
                    "the fresh flush was not a stall: ${fresh.waitedMs}ms",
                )
                val recorded = synchronized(stalls) { stalls.toList() }
                assertTrue(
                    // Reject by stream count regardless of run: the stale flush could wrongly carry the new
                    // run ID, and that must fail here rather than slip past a run-ID-specific check.
                    recorded.none { it.label == "flushAll" && it.queueDepth == 1 },
                    "the replaced run's one-stream flush stall was published: $recorded",
                )
                assertEquals(
                    1,
                    recorded.count { it.label == "flushAll" && it.queueDepth == 2 },
                    "the fresh flush stall never published: $recorded",
                )
            } finally {
                // Release the parked log line, then stop the scope and wait for it before restoring
                // the global writers, so no in-flight write can reach the restored writers.
                releaseFlush.countDown()
                try {
                    scope.cancel()
                    withTimeout(5_000) { scopeJob.join() }
                } finally {
                    Logger.setLogWriters(savedWriters)
                }
            }
        }

    @Test
    fun `a restart while a report logs does not open the new window before its first op`() =
        runBlocking {
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            val queue = StreamWorkQueue(scope)
            val reports = Collections.synchronizedList(mutableListOf<StreamProfileSnapshot>())
            val laterReport = CompletableDeferred<StreamProfileSnapshot>()
            StreamProfiling.onReport = {
                reports += it
                if (it.topOps.contains("later-summary")) laterReport.complete(it)
            }
            val reportLogging = CountDownLatch(1)
            val releaseReport = CountDownLatch(1)
            val savedWriters = Logger.config.logWriterList
            val scopeJob = scope.coroutineContext[Job]!!
            Logger.setLogWriters(
                object : LogWriter() {
                    override fun log(
                        severity: Severity,
                        message: String,
                        tag: String,
                        throwable: Throwable?,
                    ) {
                        if (tag != "StreamWorkQueue") return
                        if (" ops in " in message) {
                            reportLogging.countDown()
                            releaseReport.await()
                        }
                    }
                },
            )
            try {
                // Build a full window for the first run and stop inside its summary line.
                queue.submit("warmup") {}
                // Drain before timing the interval so the window's clock really starts at the warmup.
                queue.awaitFlushed()
                delay(StreamProfiling.reportInterval.inWholeMilliseconds + 100)
                queue.submit("report") {}
                assertTrue(reportLogging.await(5, TimeUnit.SECONDS), "the report never reached the log writer")

                // Stop and restart while the old report is still logging. Its final reset must keep the
                // old run's id, or it would open the new run's window before the new run does any work.
                StreamProfiling.enabled = false
                // Queue an unprofiled marker behind the blocked report op while profiling is off:
                // awaiting it proves the old report has finished and performed its reset before the
                // idle gap starts, so a slow writer cannot shrink that gap below the report interval.
                val reportFinished = CompletableDeferred<Unit>()
                queue.submit("report-finished") { reportFinished.complete(Unit) }
                StreamProfiling.enabled = true
                releaseReport.countDown()
                withTimeout(5_000) { reportFinished.await() }

                // Leave the restarted run idle for longer than a whole report interval.
                delay(StreamProfiling.reportInterval.inWholeMilliseconds + 100)

                // The new run's first op is short: its window must open at this op, so the idle time
                // before it cannot be folded into a report. Let that window expire and make a later op
                // close it: awaiting that summary proves any earlier one already reached the callback,
                // so the count below is final rather than a snapshot of a half-drained publisher.
                queue.submit("fresh-first") {}
                queue.awaitFlushed()
                delay(StreamProfiling.reportInterval.inWholeMilliseconds + 100)
                queue.submit("later-summary") {}
                val later = withTimeout(5_000) { laterReport.await() }
                val recordedReports = synchronized(reports) { reports.toList() }
                assertEquals(
                    1,
                    recordedReports.size,
                    "an idle gap was folded into the restarted run's first report: $recordedReports",
                )
                assertTrue(
                    later.topOps.contains("fresh-first"),
                    "the restarted run's window did not open at its first op: ${later.topOps}",
                )
                assertTrue(later.topOps.contains("later-summary"), "unexpected breakdown: ${later.topOps}")
            } finally {
                // Release the parked report line, then stop the scope and wait for it before restoring
                // the global writers, so no in-flight write can reach the restored writers.
                releaseReport.countDown()
                try {
                    scope.cancel()
                    withTimeout(5_000) { scopeJob.join() }
                } finally {
                    Logger.setLogWriters(savedWriters)
                }
            }
        }

    @Test
    fun `a throwing stall callback does not drop the stalled op`() =
        runBlocking {
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            val queue = StreamWorkQueue(scope)
            val started = CompletableDeferred<Unit>()
            val gate = CompletableDeferred<Unit>()
            val ran = CompletableDeferred<Unit>()
            val calls = AtomicInteger()
            val queuedStall = CompletableDeferred<StreamStallEvent>()
            val laterStall = CompletableDeferred<StreamStallEvent>()
            // Telemetry must never interrupt the work it observes.
            StreamProfiling.onStall = {
                calls.incrementAndGet()
                when (it.label) {
                    // Signal this exact payload first: awaiting it proves this callback, and not the
                    // blocker's, is the one the publisher reached.
                    "queued" -> {
                        queuedStall.complete(it)
                        error("telemetry callback failed")
                    }

                    "later-stall" -> {
                        laterStall.complete(it)
                    }
                }
            }
            try {
                queue.submit("blocker") {
                    started.complete(Unit)
                    gate.await()
                }
                started.await()
                // Sits behind the blocker past the stall threshold, so its callback is invoked.
                queue.submit("queued") { ran.complete(Unit) }
                delay(60)
                gate.complete(Unit)
                queue.awaitFlushed()
                val stall = withTimeout(5_000) { queuedStall.await() }
                assertEquals("queued", stall.label)
                assertTrue(calls.get() >= 1, "the throwing callback was never reached")
                // The stalled op still ran, and a stall published after the throwing callback still
                // reached the sink: the failure did not stop the publisher.
                withTimeout(5_000) { ran.await() }
                val laterStarted = CompletableDeferred<Unit>()
                val laterGate = CompletableDeferred<Unit>()
                queue.submit("later-blocker") {
                    laterStarted.complete(Unit)
                    laterGate.await()
                }
                laterStarted.await()
                queue.submit("later-stall") {}
                delay(60)
                laterGate.complete(Unit)
                queue.awaitFlushed()
                assertEquals("later-stall", withTimeout(5_000) { laterStall.await() }.label)
            } finally {
                scope.cancel()
            }
        }

    @Test
    fun `a window closing with a pending slow flush reports it with the op that scheduled it`() =
        runBlocking {
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            val queue = StreamWorkQueue(scope)
            val reports = Collections.synchronizedList(mutableListOf<StreamProfileSnapshot>())
            val flushWindow = CompletableDeferred<StreamProfileSnapshot>()
            // The publisher drains reports before flush stalls, so awaiting the window alone does not
            // mean both flushes have been delivered. Await each flush payload on its own instead.
            val firstFlushStall = CompletableDeferred<StreamStallEvent>()
            val secondFlushStall = CompletableDeferred<StreamStallEvent>()
            val flushStallCount = AtomicInteger()
            StreamProfiling.onReport = {
                reports += it
                if (it.flushCount == 2) flushWindow.complete(it)
            }
            StreamProfiling.onStall = {
                if (it.label == "flushAll") {
                    when (flushStallCount.getAndIncrement()) {
                        0 -> firstFlushStall.complete(it)
                        1 -> secondFlushStall.complete(it)
                    }
                }
            }
            val windowMs = StreamProfiling.reportInterval.inWholeMilliseconds + 100
            val firstOpMs = 10L
            val firstFlushMs = 40L
            val secondFlushMs = 120L
            try {
                // An earlier op with a short flush: one sample of the pair the window will average.
                queue.submit("first-op") {
                    Thread.sleep(firstOpMs)
                    queue.scheduleFlush { Thread.sleep(firstFlushMs) }
                }
                queue.awaitFlushed()

                queue.submit("slow-op") {
                    // A different flush duration; it is scheduled here but runs after the op.
                    queue.scheduleFlush { Thread.sleep(secondFlushMs) }
                    // Finish after the interval, so the window is already overdue when the flush runs.
                    Thread.sleep(windowMs)
                }
                // The flush that follows the op must close the window the op opened, instead of the
                // op reporting alone and stranding its flush.
                val (window, firstFlush, secondFlush) =
                    withTimeout(4 * windowMs) {
                        val window = flushWindow.await()
                        Triple(window, firstFlushStall.await(), secondFlushStall.await())
                    }

                val flushStalls = listOf(firstFlush, secondFlush)
                assertEquals(listOf("flushAll", "flushAll"), flushStalls.map { it.label })
                assertTrue(flushStalls.all { it.waitedMs >= StreamProfiling.stallThreshold.inWholeMilliseconds })
                assertTrue(
                    firstFlush.waitedMs >= firstFlushMs * 0.8,
                    "the first flush was not timed: ${firstFlush.waitedMs}ms",
                )
                assertTrue(
                    secondFlush.waitedMs >= secondFlushMs * 0.8,
                    "the second flush was not timed: ${secondFlush.waitedMs}ms",
                )
                assertTrue(window.ops >= 2, "the ops that scheduled the flushes were left out of the window")
                assertTrue(window.topOps.contains("first-op"), "the first op was not summarized: ${window.topOps}")
                assertTrue(window.topOps.contains("slow-op"), "the slow op was not summarized: ${window.topOps}")
                assertEquals(2, window.flushCount)
                // Derive the expected aggregates from the samples the flush stalls reported, so a
                // regression that publishes the shorter duration as the average fails here.
                val expectedAvgFlushMs = flushStalls.map { it.waitedMs }.average()
                val expectedMaxFlushMs = flushStalls.maxOf { it.waitedMs }
                assertTrue(
                    kotlin.math.abs(window.avgFlushMs - expectedAvgFlushMs) <= 1.0,
                    "average flush was ${window.avgFlushMs}ms, not the mean of the samples $flushStalls",
                )
                assertTrue(
                    kotlin.math.abs(window.maxFlushMs - expectedMaxFlushMs) <= 1.0,
                    "maximum flush was ${window.maxFlushMs}ms, not the longer sample $expectedMaxFlushMs",
                )
                assertTrue(
                    window.maxFlushMs > window.avgFlushMs,
                    "average and maximum came from the same sample: avg=${window.avgFlushMs} max=${window.maxFlushMs}",
                )
                // Flush aggregates must not be copied from op execution, which dominated this window.
                assertTrue(
                    window.avgFlushMs < window.avgExecMs / 4,
                    "flush average was ${window.avgFlushMs}ms against op average ${window.avgExecMs}ms",
                )
                assertTrue(
                    window.maxFlushMs < window.avgExecMs / 4,
                    "flush maximum was ${window.maxFlushMs}ms against op average ${window.avgExecMs}ms",
                )
                assertTrue(window.avgWaitMs > 0.0)
                assertTrue(window.avgExecMs > 0.0)
                assertTrue(expectedAvgFlushMs < window.avgExecMs)
            } finally {
                scope.cancel()
            }
        }

    @Test
    fun `a first flush after profiling starts reports without another submission`() =
        runBlocking {
            // The op is admitted while profiling is off, so it is unwrapped. Its flush is then the
            // new run's first sample, and must open the window before flushing, not after.
            StreamProfiling.enabled = false
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            val queue = StreamWorkQueue(scope)
            val firstFlushReport = CompletableDeferred<StreamProfileSnapshot>()
            StreamProfiling.onReport = { if (it.flushCount == 1) firstFlushReport.complete(it) }
            val windowMs = StreamProfiling.reportInterval.inWholeMilliseconds + 100
            val started = CompletableDeferred<Unit>()
            val gate = CompletableDeferred<Unit>()
            try {
                queue.submit("pre-run") {
                    queue.scheduleFlush { Thread.sleep(windowMs) }
                    started.complete(Unit)
                    gate.await()
                }
                started.await()
                // Profiling starts while the already-running op cannot be wrapped any more.
                StreamProfiling.enabled = true
                gate.complete(Unit)
                // Nothing else is ever submitted: only this flush can close the window.
                val window = withTimeout(4 * windowMs) { firstFlushReport.await() }
                assertEquals(0, window.ops, "the unprofiled op must not be counted")
                assertEquals(1, window.flushCount)
                assertTrue(
                    window.windowMs >= StreamProfiling.reportInterval.inWholeMilliseconds,
                    "the flush window only covered ${window.windowMs}ms",
                )
            } finally {
                gate.complete(Unit)
                scope.cancel()
            }
        }

    @Test
    fun `a throwing log writer does not stop the queue`() =
        runBlocking {
            // Admitted while profiling is off, so the summary is written by flushAll() itself: there
            // is no surrounding runOp to swallow a throwing writer.
            StreamProfiling.enabled = false
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            val queue = StreamWorkQueue(scope)
            val flushStalls = AtomicInteger()
            val summaries = AtomicInteger()
            val savedWriters = Logger.config.logWriterList
            val scopeJob = scope.coroutineContext[Job]!!
            Logger.setLogWriters(
                object : LogWriter() {
                    override fun log(
                        severity: Severity,
                        message: String,
                        tag: String,
                        throwable: Throwable?,
                    ) {
                        if (tag != "StreamWorkQueue") return
                        when {
                            message.contains("STALL: flushAll") -> {
                                flushStalls.incrementAndGet()
                                error("log writer failed")
                            }

                            " ops in " in message -> {
                                summaries.incrementAndGet()
                                error("log writer failed")
                            }
                        }
                    }
                },
            )
            val ran = AtomicInteger()
            val started = CompletableDeferred<Unit>()
            val gate = CompletableDeferred<Unit>()
            // Await the two payloads this test is about: the drain barrier can itself stall, so a
            // generic telemetry wait could count that stall instead of the slow flush's.
            val flushStall = CompletableDeferred<StreamStallEvent>()
            val flushReport = CompletableDeferred<StreamProfileSnapshot>()
            StreamProfiling.onStall = { if (it.label == "flushAll") flushStall.complete(it) }
            StreamProfiling.onReport = { if (it.flushCount >= 1) flushReport.complete(it) }
            try {
                queue.submit("flush") {
                    ran.incrementAndGet()
                    // Long enough to stall and to close the window from inside flushAll().
                    queue.scheduleFlush { Thread.sleep(StreamProfiling.reportInterval.inWholeMilliseconds + 100) }
                    started.complete(Unit)
                    gate.await()
                }
                started.await()
                // Profiling starts while the already-running op cannot be wrapped any more.
                StreamProfiling.enabled = true
                gate.complete(Unit)
                // The slow flush's stall and summary lines are both handed to the publisher; the
                // consumer must survive them and still release this barrier.
                withTimeout(10_000) { queue.awaitFlushed() }
                // Both lines are written off the consumer, so wait for each payload's callback before
                // asserting; the barrier's own op-wait stall cannot satisfy either wait.
                withTimeout(5_000) { flushStall.await() }
                withTimeout(5_000) { flushReport.await() }

                assertTrue(flushStalls.get() >= 1, "the flush stall line was never written")
                assertTrue(summaries.get() >= 1, "the summary line was never written")

                // A separate op must still run after the throwing lines.
                queue.submit("after-throw") { ran.incrementAndGet() }
                withTimeout(5_000) { queue.awaitFlushed() }
                assertEquals(2, ran.get(), "the queue stopped running ops after a throwing log writer")
            } finally {
                gate.complete(Unit)
                try {
                    scope.cancel()
                    withTimeout(5_000) { scopeJob.join() }
                } finally {
                    Logger.setLogWriters(savedWriters)
                }
            }
        }

    @Test
    fun `a parked telemetry sink does not hold later flushes`() =
        runBlocking {
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            val queue = StreamWorkQueue(scope)
            val sinkParked = CompletableDeferred<Unit>()
            val releaseSink = CompletableDeferred<Unit>()
            val secondFlushed = CompletableDeferred<Unit>()
            // The first flush stalls, so its telemetry parks the sink the publisher writes to.
            StreamProfiling.onStall = {
                if (it.label == "flushAll") {
                    sinkParked.complete(Unit)
                    runBlocking { releaseSink.await() }
                }
            }
            try {
                queue.submit("first") {
                    queue.scheduleFlush { Thread.sleep(60) }
                }
                withTimeout(5_000) { sinkParked.await() }

                // The sink is still parked: this submit, its flush, and the drain barrier must all
                // complete anyway, or telemetry is creating the backpressure it exists to measure.
                queue.submit("second") { queue.scheduleFlush { secondFlushed.complete(Unit) } }
                withTimeout(5_000) { secondFlushed.await() }
                withTimeout(5_000) { queue.awaitFlushed() }
            } finally {
                releaseSink.complete(Unit)
                scope.cancel()
            }
        }

    @Test
    fun `a slow flush and the window summary survive a burst of op-wait stalls`() =
        runBlocking {
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            val queue = StreamWorkQueue(scope)
            val stalls = Collections.synchronizedList(mutableListOf<StreamStallEvent>())
            val messages = Collections.synchronizedList(mutableListOf<String>())
            val flushStall = CompletableDeferred<StreamStallEvent>()
            // The second flush touches two streams, the first only one: a scheduler delay that
            // lengthens the first flush can no longer be mistaken for the second.
            val twoStreamFlushStall = CompletableDeferred<StreamStallEvent>()
            val summary = CompletableDeferred<StreamProfileSnapshot>()
            val publisherParked = CompletableDeferred<Unit>()
            val releasePublisher = CompletableDeferred<Unit>()
            val slowFlush = 60L
            val queuedOps = 12
            // The publisher drains the burst FIFO, so the burst's final op-wait stall is the last item
            // it emits for the burst: wait on it before judging what the burst recorded.
            val lastBurstStall = CompletableDeferred<Unit>()
            StreamProfiling.onReport = { summary.complete(it) }
            StreamProfiling.onStall = {
                stalls += it
                if (it.label == "flushAll") {
                    if (it.queueDepth == 1) {
                        flushStall.complete(it)
                    } else if (it.queueDepth == 2) {
                        twoStreamFlushStall.complete(it)
                    }
                } else {
                    if (it.label == "queued-${queuedOps - 1}") lastBurstStall.complete(Unit)
                    if (!publisherParked.isCompleted) {
                        // Park on the first op-wait stall, so everything after it queues undrained.
                        publisherParked.complete(Unit)
                        runBlocking { releasePublisher.await() }
                    }
                }
            }
            val savedWriters = Logger.config.logWriterList
            Logger.setLogWriters(
                object : LogWriter() {
                    override fun log(
                        severity: Severity,
                        message: String,
                        tag: String,
                        throwable: Throwable?,
                    ) {
                        if (tag == "StreamWorkQueue") messages += message
                    }
                },
            )
            val started = CompletableDeferred<Unit>()
            val gate = CompletableDeferred<Unit>()
            val burstStarted = CompletableDeferred<Unit>()
            val burstGate = CompletableDeferred<Unit>()
            val scopeJob = scope.coroutineContext[Job]!!
            try {
                queue.submit("blocker") {
                    started.complete(Unit)
                    gate.await()
                }
                started.await()
                // The next op waits behind the held blocker past the stall threshold, and the
                // publisher parks on its stall, so everything below queues undrained.
                queue.submit("first-stall") {}
                delay(60)
                gate.complete(Unit)
                withTimeout(10_000) { publisherParked.await() }
                // Queue the two items that must survive *before* the burst: a single shared
                // DROP_OLDEST buffer would have to drop them to make room for the traffic below.
                delay(StreamProfiling.reportInterval.inWholeMilliseconds + 100)
                queue.submit("closes-window") {}
                withTimeout(10_000) { queue.awaitFlushed() }
                // One stream, then two: the second flush cannot be mistaken for the first by its time.
                queue.submit("slow-flush-0") { queue.scheduleFlush { Thread.sleep(slowFlush) } }
                withTimeout(10_000) { queue.awaitFlushed() }
                queue.submit("slow-flush-1") {
                    queue.scheduleFlush { Thread.sleep(slowFlush) }
                    queue.scheduleFlush { Thread.sleep(slowFlush) }
                }
                withTimeout(10_000) { queue.awaitFlushed() }
                assertFalse(summary.isCompleted, "the summary reached the sink while the publisher was parked")
                assertFalse(flushStall.isCompleted, "the flush stall reached the sink while the publisher was parked")
                assertFalse(twoStreamFlushStall.isCompleted, "the second flush stall reached the sink while parked")

                // Now the burst: more op-wait stalls than the op-stall buffer holds, so some of them
                // must be dropped for the protected items above to survive.
                queue.submit("burst-blocker") {
                    burstStarted.complete(Unit)
                    burstGate.await()
                }
                burstStarted.await()
                repeat(queuedOps) { i -> queue.submit("queued-$i") {} }
                delay(60)
                burstGate.complete(Unit)
                // Its barrier lands behind every burst op, so this returns only once they all ran.
                withTimeout(10_000) { queue.awaitFlushed() }
                releasePublisher.complete(Unit)

                val reported = withTimeout(5_000) { twoStreamFlushStall.await() }
                assertEquals("flushAll", reported.label)
                assertEquals(2, reported.queueDepth, "the second flush was not the two-stream one: $reported")
                assertTrue(
                    reported.waitedMs >= slowFlush * 1.5,
                    "the long flush was not timed: ${reported.waitedMs}ms",
                )
                val window = withTimeout(5_000) { summary.await() }
                assertTrue(window.ops >= 3, "the summary did not cover the protected window: ${window.ops} ops")
                assertTrue(
                    window.windowMs >= StreamProfiling.reportInterval.inWholeMilliseconds,
                    "window was only ${window.windowMs}ms",
                )
                // The op-stall FIFO drains the burst, so its final stall proves the burst was
                // recorded. Then stop the publisher before inspecting the lists it appends to.
                withTimeout(5_000) { lastBurstStall.await() }
                scope.cancel()
                withTimeout(5_000) { scopeJob.join() }
                val recordedStalls = synchronized(stalls) { stalls.toList() }
                val recordedMessages = synchronized(messages) { messages.toList() }
                // The burst really did exceed the op-stall buffer, or this proves nothing.
                val burstStallsSurvived = recordedStalls.count { it.label.startsWith("queued-") }
                assertTrue(
                    burstStallsSurvived < queuedOps,
                    "the op-stall buffer never overfilled: $burstStallsSurvived of $queuedOps survived: $recordedStalls",
                )
                // Neither protected item may be dropped to make room for the burst: both reached their
                // callbacks (awaited above) and their log lines, the latter matched to its own stream
                // count rather than to either flush's time.
                assertTrue(
                    recordedMessages.any { " ops in " in it },
                    "the window summary was never logged: $recordedMessages",
                )
                assertTrue(
                    recordedMessages.any { "STALL: flushAll" in it && "for 2 streams" in it },
                    "the second flush was never logged with its stream count: $recordedMessages",
                )
            } finally {
                try {
                    scope.cancel()
                    releasePublisher.complete(Unit)
                    gate.complete(Unit)
                    burstGate.complete(Unit)
                    withTimeout(5_000) { scopeJob.join() }
                } finally {
                    Logger.setLogWriters(savedWriters)
                }
            }
        }

    @Test
    fun `cancelling the queue while a sink is parked drops its buffered telemetry`() =
        runBlocking {
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            val queue = StreamWorkQueue(scope)
            val messages = Collections.synchronizedList(mutableListOf<String>())
            val parked = CompletableDeferred<Unit>()
            val releaseSink = CompletableDeferred<Unit>()
            var parkedLabel: String? = null
            // The publisher logs an item before invoking its sink, so the item that parks it was
            // already written; the ones queued behind it must never be written after cancellation.
            StreamProfiling.onStall = { event ->
                if (parkedLabel == null) {
                    parkedLabel = event.label
                    parked.complete(Unit)
                    runBlocking { releaseSink.await() }
                }
            }
            val savedWriters = Logger.config.logWriterList
            Logger.setLogWriters(
                object : LogWriter() {
                    override fun log(
                        severity: Severity,
                        message: String,
                        tag: String,
                        throwable: Throwable?,
                    ) {
                        if (tag == "StreamWorkQueue") messages += message
                    }
                },
            )
            val started = CompletableDeferred<Unit>()
            val gate = CompletableDeferred<Unit>()
            val queuedOps = 6
            val scopeJob = scope.coroutineContext[Job]!!
            try {
                queue.submit("blocker") {
                    started.complete(Unit)
                    gate.await()
                }
                started.await()
                // Each waits behind the blocker past the threshold, so each enqueues an op-wait stall.
                repeat(queuedOps) { index -> queue.submit("queued-$index") {} }
                delay(60)
                gate.complete(Unit)
                withTimeout(10_000) { parked.await() }
                // The barrier proves every queued stall is now buffered behind the parked sink.
                withTimeout(10_000) { queue.awaitFlushed() }
                scope.cancel()
            } finally {
                // Cancel before releasing the sink: if anything above timed out, joining an active
                // SupervisorJob would block, and the parked publisher must still be unblocked.
                try {
                    scope.cancel()
                    releaseSink.complete(Unit)
                    gate.complete(Unit)
                    // Let the parked publisher return and settle before judging what it wrote.
                    withTimeout(5_000) { scopeJob.join() }
                } finally {
                    // Restore the process-wide log writers even if the join above timed out.
                    Logger.setLogWriters(savedWriters)
                }
            }

            val parkedItem = parkedLabel
            assertNotNull(parkedItem)
            val recordedMessages = synchronized(messages) { messages.toList() }
            assertTrue(
                recordedMessages.any { "'$parkedItem'" in it },
                "the parked item should have been logged: $recordedMessages",
            )
            val leaked =
                recordedMessages.filter { message ->
                    (0 until queuedOps).any { index ->
                        val label = "queued-$index"
                        label != parkedItem && "'$label'" in message
                    }
                }
            assertTrue(leaked.isEmpty(), "buffered telemetry was logged after cancellation: $leaked")
        }

    @Test
    fun `parked sinks in other queues do not starve the Default or IO pools`() =
        runBlocking {
            // One publisher per queue. Size the park from the same knobs kotlinx.coroutines uses,
            // rather than capping below the real size: on a larger pool an uncounted worker would
            // still drain the probe and hide a publisher that had moved back to a shared dispatcher.
            // Publishers now own a one-slot view each, so all of them can start concurrently.
            val workers = maxOf(defaultPoolSize, ioPoolSize)
            val parked = CountDownLatch(workers)
            val release = CountDownLatch(1)
            StreamProfiling.onStall = {
                parked.countDown()
                release.await()
            }
            val blockerScopes = (1..workers).map { CoroutineScope(SupervisorJob() + Dispatchers.Default) }
            val blockers = blockerScopes.map { StreamWorkQueue(it) }
            val probeScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            val probeQueue = StreamWorkQueue(probeScope)
            // The probes get their own threads, so a starved Default/IO pool fails the bounded
            // latches instead of leaving the probes suspended with no dispatcher to resume them.
            val probeDispatcher =
                Executors
                    .newFixedThreadPool(2) { runnable ->
                        Thread(runnable, "profiling-probe").apply {
                            isDaemon = true
                        }
                    }.asCoroutineDispatcher()
            val probeJobsScope = CoroutineScope(SupervisorJob() + probeDispatcher)
            val flushed = CountDownLatch(1)
            val drained = CountDownLatch(1)
            val ioRan = CountDownLatch(1)
            val drainedProbe: Job =
                probeJobsScope.launch(start = CoroutineStart.LAZY) {
                    withTimeout(10_000) { probeQueue.awaitFlushed() }
                    drained.countDown()
                }
            val ioProbe: Job =
                probeJobsScope.launch(start = CoroutineStart.LAZY) {
                    withTimeout(10_000) { withContext(Dispatchers.IO) { ioRan.countDown() } }
                }
            try {
                // Each queue's slow flush stalls, parking its publisher in the shared sink.
                for (queue in blockers) {
                    queue.submit("slow-flush") { queue.scheduleFlush { Thread.sleep(30) } }
                }
                assertTrue(parked.await(20, TimeUnit.SECONDS), "not every queue parked its sink")
                // Every sink is parked: a separate queue must still run its op and publish the
                // flush it scheduled on the Default pool. Await the publish through a bounded latch
                // so a starved Default pool fails here instead of leaving the barrier wait hanging.
                probeQueue.submit("probe") { probeQueue.scheduleFlush { flushed.countDown() } }
                assertTrue(flushed.await(10, TimeUnit.SECONDS), "the probe flush never executed")
                // Drain the probe queue's barrier and run ordinary IO from their own threads, so a
                // starved pool fails the bounded latch instead of leaving a suspension waiting on a
                // dispatcher slot that no worker will free.
                drainedProbe.start()
                ioProbe.start()
                assertTrue(drained.await(10, TimeUnit.SECONDS), "the probe queue never drained")
                // Ordinary IO must also stay available: the publishers' views must not occupy the
                // shared IO slots Wrayth uses for its socket reader and peer EOF observer.
                assertTrue(ioRan.await(10, TimeUnit.SECONDS), "ordinary IO work was starved while the sinks were parked")
            } finally {
                release.countDown()
                drainedProbe.cancel()
                ioProbe.cancel()
                (blockerScopes + probeScope + probeJobsScope).forEach { it.cancel() }
                drainedProbe.join()
                ioProbe.join()
                probeDispatcher.close()
            }
        }

    @Test
    fun `a stall burst cannot evict the summary that closed its window`() =
        runBlocking {
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            val queue = StreamWorkQueue(scope)
            val parked = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            val summary = CompletableDeferred<StreamProfileSnapshot>()
            val parkedOnce = AtomicBoolean(false)
            StreamProfiling.onStall = {
                if (parkedOnce.compareAndSet(false, true)) {
                    parked.complete(Unit)
                    runBlocking { release.await() }
                }
            }
            StreamProfiling.onReport = { summary.complete(it) }
            val windowStarted = CompletableDeferred<Unit>()
            try {
                // A slow first flush stalls, parking the publisher on that first stall.
                queue.submit("first") {
                    queue.scheduleFlush { Thread.sleep(60) }
                    windowStarted.complete(Unit)
                }
                withTimeout(5_000) { parked.await() }
                windowStarted.await()

                // Close the window while the handoff cannot drain: its summary is queued behind
                // the parked sink, with its counters already reset.
                delay(StreamProfiling.reportInterval + 100.milliseconds)
                queue.submit("closes-window") {}
                withTimeout(5_000) { queue.awaitFlushed() }

                // A barrier after each op keeps the flushes from coalescing, so each iteration is
                // its own stall: more than the handoff's stall capacity, all behind the summary.
                repeat(8) { index ->
                    queue.submit("storm-$index") { queue.scheduleFlush { Thread.sleep(20) } }
                    withTimeout(5_000) { queue.awaitFlushed() }
                }

                release.complete(Unit)

                // The summary that closed the window must survive the stall burst after it.
                val closesWindow = withTimeout(5_000) { summary.await() }
                assertEquals(2, closesWindow.ops, "the surviving summary did not describe its window: ${closesWindow.topOps}")
                assertEquals(1, closesWindow.flushCount, "the surviving summary lost its window's flush")
            } finally {
                release.complete(Unit)
                scope.cancel()
            }
        }

    @Test
    fun `stream diagnostics hooks enforce thresholds and report one backlog peak per overload`() =
        runBlocking {
            val spikes = mutableListOf<Triple<Double, Int, Int>>()
            val calls = mutableListOf<Int>()
            StreamDiagnostics.onStreamParseSpike = { d, h, a -> spikes += Triple(d, h, a) }
            StreamDiagnostics.onStreamQueueBacklog = { calls += it }
            StreamDiagnostics.recordParseSpike(25.0, 1, 2)
            StreamDiagnostics.recordQueueBacklog(101)
            assertTrue(spikes.isEmpty() && calls.isEmpty())
            StreamDiagnostics.enabled = true
            StreamDiagnostics.recordParseSpike(24.99, 1, 1)
            StreamDiagnostics.recordQueueBacklog(100)
            assertTrue(spikes.isEmpty() && calls.isEmpty())
            StreamDiagnostics.recordParseSpike(25.0, 2, 3)
            assertEquals(listOf(Triple(25.0, 2, 3)), spikes)
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            val queue = StreamWorkQueue(scope)
            try {
                suspend fun overload(count: Int) {
                    val begun = CompletableDeferred<Unit>()
                    val release = CompletableDeferred<Unit>()
                    val done = CompletableDeferred<Unit>()
                    val gate = count > 260
                    queue.submit("blocker") {
                        begun.complete(Unit)
                        release.await()
                    }
                    begun.await()
                    repeat(count) { i ->
                        if (gate && i == 260) {
                            queue.submit("late") {
                                repeat(100) { queue.submit("extra$it") {} }
                                queue.submit("done") { done.complete(Unit) }
                            }
                        } else if (!gate && i == count - 1) {
                            queue.submit("done") { done.complete(Unit) }
                        } else {
                            queue.submit("op$i") {}
                        }
                    }
                    release.complete(Unit)
                    withTimeout(5_000) { done.await() }
                    withTimeout(5_000) { queue.awaitFlushed() }
                }
                overload(400)
                overload(105)
                assertEquals(listOf(400, 105), calls)
            } finally {
                scope.cancel()
            }
        }

    @Test
    fun `cancelling a producer after it receives capacity does not leak capacity`() =
        runBlocking {
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            val queue = StreamWorkQueue(scope, capacity = 1)
            val scheduler = TestCoroutineScheduler()
            val producerScope = CoroutineScope(SupervisorJob() + StandardTestDispatcher(scheduler))
            val blockerStarted = CompletableDeferred<Unit>()
            val blockerGate = CompletableDeferred<Unit>()
            val fillerStarted = CompletableDeferred<Unit>()
            val fillerGate = CompletableDeferred<Unit>()
            val cancelledRan = AtomicBoolean(false)
            val queuedBehindRan = CompletableDeferred<Unit>()
            val followUpRan = CompletableDeferred<Unit>()
            try {
                queue.submit("blocker") {
                    blockerStarted.complete(Unit)
                    blockerGate.await()
                }
                withTimeout(5_000) { blockerStarted.await() }
                queue.submit("filler") {
                    fillerStarted.complete(Unit)
                    fillerGate.await()
                }

                val cancelledProducer =
                    producerScope.launch {
                        queue.submit("cancelled") { cancelledRan.set(true) }
                    }
                val queuedBehind =
                    producerScope.launch {
                        queue.submit("queued-behind") { queuedBehindRan.complete(Unit) }
                    }
                // Both producers now suspend waiting for capacity.
                scheduler.runCurrent()

                // Releasing the blocker pops the filler and grants capacity to cancelledProducer,
                // scheduling its resumption on scheduler without running it yet.
                blockerGate.complete(Unit)
                withTimeout(5_000) { fillerStarted.await() }

                // Cancel after capacity was granted, before the producer resumes to enqueue.
                cancelledProducer.cancel()
                scheduler.runCurrent()
                cancelledProducer.join()

                fillerGate.complete(Unit)
                withTimeout(5_000) { queuedBehindRan.await() }
                queuedBehind.join()

                queue.submit("follow-up") { followUpRan.complete(Unit) }
                withTimeout(5_000) { followUpRan.await() }
                withTimeout(5_000) { queue.awaitFlushed() }
                assertFalse(cancelledRan.get())
            } finally {
                blockerGate.complete(Unit)
                fillerGate.complete(Unit)
                producerScope.cancel()
                scope.cancel()
            }
        }

    @Test
    fun `consumer shutdown wakes blocked producers and rejects late enqueue or tail join`() =
        runBlocking {
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            val queue = StreamWorkQueue(scope, capacity = 1)
            val scheduler = TestCoroutineScheduler()
            val producerScope = CoroutineScope(SupervisorJob() + StandardTestDispatcher(scheduler))
            val blockerStarted = CompletableDeferred<Unit>()
            val blockerGate = CompletableDeferred<Unit>()
            val fillerStarted = CompletableDeferred<Unit>()
            val fillerGate = CompletableDeferred<Unit>()
            val blockedOutcome = CompletableDeferred<Result<Unit>>()
            val racedOutcome = CompletableDeferred<Result<Unit>>()
            val ranAfterStop = AtomicBoolean(false)
            try {
                queue.submit("blocker") {
                    blockerStarted.complete(Unit)
                    blockerGate.await()
                }
                withTimeout(5_000) { blockerStarted.await() }
                queue.submit("filler") {
                    fillerStarted.complete(Unit)
                    fillerGate.await()
                }

                // First waiter will receive capacity when filler pops; second remains blocked on shutdown.
                producerScope.launch {
                    racedOutcome.complete(runCatching { queue.submit("raced") { ranAfterStop.set(true) } })
                }
                producerScope.launch {
                    blockedOutcome.complete(runCatching { queue.submit("blocked") { ranAfterStop.set(true) } })
                }
                scheduler.runCurrent()

                // Filler pops and grants capacity to racedProducer, whose resumption stays paused on scheduler.
                blockerGate.complete(Unit)
                withTimeout(5_000) { fillerStarted.await() }

                // Shut down the consumer and wait until it exits before resuming either producer.
                fillerGate.complete(Unit)
                scope.cancel()
                withTimeout(5_000) { scope.coroutineContext[Job]!!.join() }

                scheduler.runCurrent()
                val blockedFailure = withTimeout(5_000) { blockedOutcome.await() }.exceptionOrNull()
                val racedFailure = withTimeout(5_000) { racedOutcome.await() }.exceptionOrNull()
                assertTrue(blockedFailure is CancellationException, "blocked producer should fail on stop, got $blockedFailure")
                assertTrue(racedFailure is CancellationException, "raced producer should fail on stop, got $racedFailure")

                val batchFailure =
                    runCatching {
                        queue.submitBatched(
                            owner = "stream",
                            maxBatchSize = 8,
                            beforeUpdate = null,
                            onUpdateError = {},
                        ) {
                            ranAfterStop.set(true)
                        }
                    }.exceptionOrNull()
                assertTrue(batchFailure is CancellationException, "tail join should fail on stop, got $batchFailure")
                assertFalse(ranAfterStop.get())
            } finally {
                blockerGate.complete(Unit)
                fillerGate.complete(Unit)
                producerScope.cancel()
                scope.cancel()
            }
        }
}
