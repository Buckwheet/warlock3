import co.touchlab.kermit.LogWriter
import co.touchlab.kermit.Logger
import co.touchlab.kermit.Severity
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestCoroutineScheduler
import kotlinx.coroutines.withTimeout
import kotlinx.io.files.SystemFileSystem
import warlockfe.warlock3.core.client.WarlockSocket
import warlockfe.warlock3.core.prefs.SettingsProblems
import warlockfe.warlock3.core.prefs.config.ClientConfigStore
import warlockfe.warlock3.core.prefs.repositories.CharacterRepository
import warlockfe.warlock3.core.prefs.repositories.ClientSettingRepository
import warlockfe.warlock3.core.prefs.repositories.LoggingRepository
import warlockfe.warlock3.core.text.StyledString
import warlockfe.warlock3.core.util.SharedDispatchers
import warlockfe.warlock3.core.util.WarlockDirs
import warlockfe.warlock3.core.window.TextStream
import warlockfe.warlock3.core.window.WindowRegistry
import warlockfe.warlock3.wrayth.network.FeedProfileSnapshot
import warlockfe.warlock3.wrayth.network.FeedProfiling
import warlockfe.warlock3.wrayth.network.FeedStallEvent
import warlockfe.warlock3.wrayth.network.WraythClient
import java.nio.file.Files
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread
import kotlin.coroutines.CoroutineContext
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.time.Clock
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant
import kotlin.time.TestTimeSource
import kotlin.time.TimeSource

// The parse/dispatch telemetry WraythClient emits for the game feed while profiling is on.
class WraythFeedProfilingTest {
    @AfterTest
    fun restoreProfiler() {
        FeedProfiling.enabled = false
        FeedProfiling.reportInterval = 5.seconds
        FeedProfiling.stallThreshold = 15.milliseconds
        FeedProfiling.onReport = null
        FeedProfiling.onStall = null
    }

    @Test
    fun enabledFeedReportsParseDispatchTotals() =
        runBlocking {
            val reports = Collections.synchronizedList(mutableListOf<FeedProfileSnapshot>())
            FeedProfiling.enabled = true
            // Report after every line, so the test does not wait out a real reporting window.
            FeedProfiling.reportInterval = Duration.ZERO
            FeedProfiling.onReport = { reports += it }
            // Long enough that the production loop's own clock reads land above a microsecond.
            val lines = listOf("<mode id=\"GAME\"/>", "<pushBold/>bold text<popBold/>".repeat(200), "a goblin arrives")

            // Publication is off the read loop, so a report can land just after the socket closes.
            runClient(lines) {
                withTimeout(5.seconds) { while (reports.size < lines.size) delay(10.milliseconds) }
            }

            assertTrue(reports.isNotEmpty(), "the client emitted no feed report")
            assertEquals(lines.size, reports.sumOf { it.lines }, "every parsed line is counted")
            assertEquals(lines.sumOf { it.length.toLong() }, reports.sumOf { it.chars }, "every line's characters are counted")
            // Each fixture line produces a different number of events: mode = 2, the 200 bold runs
            // (push, text, pop each) plus its EOL = 601, the plain line = 2. Counting lines would be 3.
            assertEquals(listOf(2, 601, 2), reports.map { it.events }, "parsed events are counted, not lines")
            // Timed by the production read loop, so hardcoding either average to zero fails here.
            assertTrue(reports.any { it.avgParseUs > 0.0 }, "no report carried a parse sample")
            assertTrue(reports.any { it.avgDispatchUs > 0.0 }, "no report carried a dispatch sample")
            // Before the character is identified, the label must not be the login key.
            assertEquals("unidentified", reports.first().tag)
            assertFalse(reports.any { it.tag == "key" }, "the feed report leaked the login key")
        }

    @Test
    fun aHeldDispatchIsChargedToDispatch() =
        runBlocking {
            val reports = Collections.synchronizedList(mutableListOf<FeedProfileSnapshot>())
            val stalls = Collections.synchronizedList(mutableListOf<FeedStallEvent>())
            val blockedLine = "a goblin is held in dispatch"
            val heldMs = 60L
            FeedProfiling.enabled = true
            // Report every line, and capture both stages' stalls, so dispatch and parse are both visible.
            FeedProfiling.reportInterval = Duration.ZERO
            FeedProfiling.stallThreshold = Duration.ZERO
            FeedProfiling.onReport = { reports += it }
            FeedProfiling.onStall = { stalls += it }
            val entered = CountDownLatch(1)
            val release = CountDownLatch(1)
            val timeSource = TestTimeSource()
            val socket = IdleSocket()
            val (client, close) =
                startClient(
                    socket,
                    BlockingWindowRegistry(blockedLine, entered, release),
                    feedTimeSource = timeSource,
                )
            try {
                client.connect("key")
                socket.send("<mode id=\"GAME\"/>")
                socket.send(blockedLine)
                assertTrue(entered.await(10, TimeUnit.SECONDS), "the blocked line never reached dispatch")
                // Advance the clock the production loop reads while dispatch is gated, so the held
                // span is exact regardless of scheduler pauses. Parse has already been measured.
                timeSource += heldMs.milliseconds
                release.countDown()
                val report =
                    withTimeout(10.seconds) {
                        var found: FeedProfileSnapshot? = null
                        while (found == null) {
                            found = synchronized(reports) { reports.firstOrNull { it.chars == blockedLine.length.toLong() } }
                            if (found == null) delay(10.milliseconds)
                        }
                        found
                    }
                val dispatchStall =
                    withTimeout(10.seconds) {
                        var found: FeedStallEvent? = null
                        while (found == null) {
                            found =
                                synchronized(stalls) {
                                    stalls.firstOrNull { it.stage == "dispatch" && it.detail.startsWith("chars=${blockedLine.length} ") }
                                }
                            if (found == null) delay(10.milliseconds)
                        }
                        found
                    }
                val parseStall =
                    withTimeout(10.seconds) {
                        var found: FeedStallEvent? = null
                        while (found == null) {
                            found =
                                synchronized(stalls) {
                                    stalls.firstOrNull { it.stage == "parse" && it.detail.startsWith("chars=${blockedLine.length} ") }
                                }
                            if (found == null) delay(10.milliseconds)
                        }
                        found
                    }
                // The injected clock moved only while dispatch was gated: the dispatch stage owns
                // exactly that span, and parse (measured before the gate) owns none of it.
                assertEquals(heldMs.toDouble(), dispatchStall.durationMs, "dispatch stall was not the held span")
                assertEquals(0.0, parseStall.durationMs, "parse was charged for time spent in dispatch")
                assertEquals(1, report.lines, "the held line's report covered more than its own window")
                assertEquals(
                    heldMs * 1_000.0,
                    report.avgDispatchUs,
                    "report dispatch average was ${report.avgDispatchUs}us, not the held $heldMs",
                )
                assertEquals(0.0, report.avgParseUs, "report parse average included the held dispatch")
            } finally {
                release.countDown()
                close()
            }
        }

    @Test
    fun aSlowStageEmitsAStallWithMetadataOnly() =
        runBlocking {
            val stalls = Collections.synchronizedList(mutableListOf<FeedStallEvent>())
            FeedProfiling.enabled = true
            // Everything is a stall, so the test does not have to make the machine slow.
            FeedProfiling.stallThreshold = Duration.ZERO
            FeedProfiling.onStall = { stalls += it }

            runClient(listOf("<mode id=\"GAME\"/>", "say secret-password"))

            val stages = stalls.map { it.stage }.toSet()
            assertEquals(setOf("parse", "dispatch"), stages, "both stages are measured")
            assertTrue(stalls.all { it.detail.startsWith("chars=") && it.detail.contains(" events=") })
            // The raw game text (which can hold commands and typed passwords) is never emitted.
            assertFalse(stalls.any { "secret-password" in it.detail })
            // Nor is the login key, on any rendered surface.
            assertFalse(stalls.any { it.tag == "key" }, "a feed stall leaked the login key")
        }

    @Test
    fun aScheduledStallReportsCompletionEvenIfItsPublisherNeverStarts() =
        runBlocking {
            val dispatcher = DrainableDispatcher()
            val entered = CountDownLatch(1)
            val release = CountDownLatch(1)
            val drained = CountDownLatch(1)
            FeedProfiling.enabled = true
            // Long enough that only the stall handoff is scheduled within the test.
            FeedProfiling.reportInterval = 30.seconds
            FeedProfiling.stallThreshold = Duration.ZERO
            FeedProfiling.onStall = { }
            val socket = IdleSocket()
            val (client, close) = startClient(socket, ioDispatcher = dispatcher, feedPublisherDispatcher = dispatcher)
            client.afterFeedStallPublisherFinished = { drained.countDown() }
            // Hold the read loop after it schedules the stall but before the publisher can be run:
            // one worker shared with the publisher keeps the queued job behind this gate.
            client.beforeFeedSampleCommit = {
                entered.countDown()
                release.await()
            }
            try {
                client.connect("key")
                socket.send("<mode id=\"GAME\"/>")
                assertTrue(entered.await(10, TimeUnit.SECONDS), "the read loop never reached the commit gate")
                // Teardown retires the scheduled publisher before its body has run. The completion
                // hook must still fire, so a fixture draining the handoff cannot hang waiting.
                client.close()
                release.countDown()
                assertTrue(drained.await(10, TimeUnit.SECONDS), "a scheduled stall publisher never reported completion")
            } finally {
                client.beforeFeedSampleCommit = null
                client.afterFeedStallPublisherFinished = null
                release.countDown()
                close()
                dispatcher.shutdown()
            }
        }

    @Test
    fun aRestartDuringADispatchKeepsOnlyFreshWork() =
        runBlocking {
            val reports = Collections.synchronizedList(mutableListOf<FeedProfileSnapshot>())
            val stalls = Collections.synchronizedList(mutableListOf<FeedStallEvent>())
            val blockedLine = "a goblin arrives in the blocked line"
            val freshLine = "ok"
            val freshReport = CompletableDeferred<FeedProfileSnapshot>()
            FeedProfiling.enabled = true
            FeedProfiling.reportInterval = Duration.ZERO
            // Everything is a stall, so a dispatch finishing after the restart would be visible.
            FeedProfiling.stallThreshold = Duration.ZERO
            FeedProfiling.onReport = {
                reports += it
                if (it.chars == freshLine.length.toLong()) freshReport.complete(it)
            }
            FeedProfiling.onStall = { stalls += it }
            val entered = CountDownLatch(1)
            val release = CountDownLatch(1)
            val run =
                thread {
                    runBlocking {
                        runClient(
                            listOf("<mode id=\"GAME\"/>", blockedLine, freshLine),
                            BlockingWindowRegistry(blockedLine, entered, release),
                        ) {
                            withTimeout(10.seconds) { freshReport.await() }
                        }
                    }
                }
            try {
                assertTrue(entered.await(10, TimeUnit.SECONDS), "the first line never reached dispatch")
                // Stop and restart while that line sits in dispatch, so its activation is replaced.
                FeedProfiling.enabled = false
                FeedProfiling.enabled = true
                release.countDown()
                run.join(10_000)
            } finally {
                release.countDown()
                run.join(5_000)
            }

            // Snapshot both lists under their lock: the publisher may still be appending.
            val reportSnapshot = synchronized(reports) { reports.toList() }
            val stallSnapshot = synchronized(stalls) { stalls.toList() }
            // Only the fresh line's window may report; the blocked line finished under no window.
            assertFalse(reportSnapshot.any { it.chars == blockedLine.length.toLong() }, "a stale line fed a report: $reportSnapshot")
            assertTrue(reportSnapshot.any { it.chars == freshLine.length.toLong() }, "the fresh line never reported: $reportSnapshot")
            assertFalse(
                stallSnapshot.any { it.stage == "dispatch" && it.detail.startsWith("chars=${blockedLine.length} ") },
                "a dispatch finishing after Stop published a stall: $stallSnapshot",
            )
        }

    @Test
    fun aParseStallIsPublishedBeforeDispatchReturns() =
        runBlocking {
            val blockedLine = "a goblin arrives in the blocked line"
            FeedProfiling.enabled = true
            FeedProfiling.stallThreshold = Duration.ZERO
            val parseSeen = CountDownLatch(1)
            FeedProfiling.onStall = {
                if (it.stage == "parse" && it.detail.startsWith("chars=${blockedLine.length} ")) parseSeen.countDown()
            }
            val entered = CountDownLatch(1)
            val release = CountDownLatch(1)
            val run =
                thread {
                    runBlocking {
                        runClient(listOf("<mode id=\"GAME\"/>", blockedLine), BlockingWindowRegistry(blockedLine, entered, release))
                    }
                }
            try {
                assertTrue(entered.await(10, TimeUnit.SECONDS), "the blocked line never reached dispatch")
                // Dispatch is still blocked here; the parse measurement finished before it started.
                assertTrue(parseSeen.await(5, TimeUnit.SECONDS), "the parse stall waited for dispatch to return")
            } finally {
                release.countDown()
                run.join(5_000)
            }
        }

    @Test
    fun aRestartWhileAFeedReportWaitsToPublishDropsTheOldRun() =
        runBlocking {
            val reports = Collections.synchronizedList(mutableListOf<FeedProfileSnapshot>())
            FeedProfiling.enabled = true
            val oldRunId = FeedProfiling.currentRunId()
            FeedProfiling.reportInterval = Duration.ZERO
            FeedProfiling.onReport = { reports += it }
            val logging = CountDownLatch(1)
            val release = CountDownLatch(1)
            val freshReported = CountDownLatch(1)
            val loggedMessages = Collections.synchronizedList(mutableListOf<String>())
            val savedWriters = Logger.config.logWriterList
            Logger.setLogWriters(
                object : LogWriter() {
                    override fun log(
                        severity: Severity,
                        message: String,
                        tag: String,
                        throwable: Throwable?,
                    ) {
                        if (tag == "WraythFeed" && " lines/" in message) {
                            loggedMessages += message
                            logging.countDown()
                            release.await()
                        }
                    }
                },
            )
            val socket = IdleSocket()
            val (client, close) = startClient(socket)
            try {
                client.connect("key")
                socket.send("<mode id=\"GAME\"/>")
                assertTrue(logging.await(10, TimeUnit.SECONDS), "the report never reached the log writer")
                assertTrue(
                    loggedMessages.any { it.startsWith("[WraythFeed] ") },
                    "the periodic line omits the required prefix: $loggedMessages",
                )
                // Stop and restart while the old run's payload is waiting to publish.
                FeedProfiling.enabled = false
                FeedProfiling.enabled = true
                val freshRunId = FeedProfiling.currentRunId()
                FeedProfiling.onReport = {
                    reports += it
                    if (it.runId == freshRunId) freshReported.countDown()
                }
                // Only now does the next line arrive, so it is measured under the fresh run.
                socket.send("a goblin arrives")
                release.countDown()

                assertTrue(freshReported.await(10, TimeUnit.SECONDS), "the fresh run never reported")
                assertFalse(reports.any { it.runId == oldRunId }, "the replaced run's report was published: $reports")
                assertTrue(reports.any { it.runId == freshRunId }, "the fresh run never reported: $reports")
            } finally {
                release.countDown()
                Logger.setLogWriters(savedWriters)
                close()
            }
        }

    @Test
    fun aThrowingFeedLogWriterDoesNotStopTheReadLoop() =
        runBlocking {
            val registry = RecordingWindowRegistry()
            val reports = AtomicInteger()
            FeedProfiling.enabled = true
            // Both feed log paths run: a stall warning from the read loop, a report from the publisher.
            FeedProfiling.reportInterval = Duration.ZERO
            FeedProfiling.stallThreshold = Duration.ZERO
            FeedProfiling.onReport = { reports.incrementAndGet() }
            val savedWriters = Logger.config.logWriterList
            Logger.setLogWriters(
                object : LogWriter() {
                    override fun log(
                        severity: Severity,
                        message: String,
                        tag: String,
                        throwable: Throwable?,
                    ) {
                        // Neither the read loop's stall log nor the publisher's report log may escape.
                        if (tag == "WraythFeed") error("feed log writer failed")
                    }
                },
            )
            try {
                runClient(listOf("<mode id=\"GAME\"/>", "first line", "second line"), registry) {
                    withTimeout(10.seconds) { while (reports.get() == 0) delay(10.milliseconds) }
                }
                val main = registry.lines("main")
                assertTrue(main.any { "first line" in it }, "a throwing stall log stopped the read loop: $main")
                assertTrue(main.any { "second line" in it }, "the read loop never reached the next line: $main")
                assertTrue(reports.get() > 0, "a throwing report log stopped the publisher")
            } finally {
                Logger.setLogWriters(savedWriters)
            }
        }

    @Test
    fun aRestartDropsSamplesLeftUnreportedAtStop() =
        runBlocking {
            val reports = Collections.synchronizedList(mutableListOf<FeedProfileSnapshot>())
            FeedProfiling.enabled = true
            // Long enough that the stopped run's completed line is still waiting to report.
            FeedProfiling.reportInterval = 30.seconds
            FeedProfiling.onReport = { reports += it }
            val socket = IdleSocket()
            val (client, close) = startClient(socket)
            try {
                client.connect("key")
                socket.send("<mode id=\"GAME\"/>")
                // The armed timer proves the line's sample is already in the stopped run's window.
                withTimeout(5.seconds) { while (client.feedTimerScheduleCount == 0) delay(10.milliseconds) }
                // Stop with that window still unreported, then Start a fresh run.
                FeedProfiling.enabled = false
                FeedProfiling.enabled = true
                FeedProfiling.reportInterval = Duration.ZERO
                socket.send("ok")
                withTimeout(10.seconds) { while (reports.isEmpty()) delay(10.milliseconds) }
                assertEquals(1, reports.single().lines, "the stopped run's line was carried into the fresh report")
                assertEquals(2L, reports.single().chars, "the fresh report carried the stopped run's characters")
            } finally {
                close()
            }
        }

    @Test
    fun anIdleWindowReportsWhileItsDispatchStallSinkIsParked() =
        runBlocking {
            val reported = CountDownLatch(1)
            FeedProfiling.enabled = true
            // Long enough that only the window's own timer can publish it.
            FeedProfiling.reportInterval = 300.milliseconds
            FeedProfiling.stallThreshold = Duration.ZERO
            val entered = CountDownLatch(1)
            val release = CountDownLatch(1)
            FeedProfiling.onStall = {
                // Park the dispatch sink only; parse stalls return immediately.
                if (it.stage == "dispatch") {
                    entered.countDown()
                    release.await()
                }
            }
            FeedProfiling.onReport = { reported.countDown() }
            val socket = IdleSocket()
            val (client, close) = startClient(socket)
            try {
                client.connect("key")
                socket.send("<mode id=\"GAME\"/>")
                assertTrue(entered.await(10, TimeUnit.SECONDS), "the dispatch stall sink was never called")
                // The sink is parked and the socket idle: the timer armed before the sink must still fire.
                assertTrue(reported.await(10, TimeUnit.SECONDS), "a parked stall sink delayed the window's report")
                assertEquals(1L, release.count, "the report waited for the sink to return")
            } finally {
                release.countDown()
                close()
            }
        }

    @Test
    fun aParkedReportDoesNotHoldTheConnectionOpen() =
        runBlocking {
            val entered = CountDownLatch(1)
            val release = CountDownLatch(1)
            FeedProfiling.enabled = true
            // A zero window publishes the line's report before the socket can go quiet.
            FeedProfiling.reportInterval = Duration.ZERO
            FeedProfiling.onReport = {
                entered.countDown()
                release.await()
            }
            val socket = IdleSocket()
            // One network worker: the read loop must still reach EOF while the sink is parked.
            val (client, close) = startClient(socket, ioDispatcher = Dispatchers.IO.limitedParallelism(1))
            try {
                client.connect("key")
                socket.send("<mode id=\"GAME\"/>")
                assertTrue(entered.await(10, TimeUnit.SECONDS), "the report sink was never called")
                // Server-side EOF while the sink is parked: teardown must not wait for the callback.
                socket.endInput()
                withTimeout(5.seconds) { while (!socket.isClosed) delay(10.milliseconds) }
                assertTrue(socket.isClosed, "the parked report held the socket open")
                assertEquals(1L, release.count, "the socket closed only after the report returned")
            } finally {
                release.countDown()
                close()
            }
        }

    @Test
    fun aReaderHandlesEofWhileTheFeedPublisherPoolIsSaturated() =
        runBlocking {
            val reports = Collections.synchronizedList(mutableListOf<FeedProfileSnapshot>())
            FeedProfiling.enabled = true
            FeedProfiling.reportInterval = Duration.ZERO
            FeedProfiling.onReport = { reports += it }
            val entered = CountDownLatch(SharedDispatchers.FEED_PARALLELISM)
            val release = CountDownLatch(1)
            val blockers =
                (1..SharedDispatchers.FEED_PARALLELISM).map {
                    launch(SharedDispatchers.feed) {
                        entered.countDown()
                        release.await()
                    }
                }
            assertTrue(entered.await(10, TimeUnit.SECONDS), "the feed publisher pool never filled")
            val sampleCommitted = CountDownLatch(1)
            val socket = IdleSocket()
            val (client, close) =
                startClient(
                    socket,
                    ioDispatcher = SharedDispatchers.io,
                    feedPublisherDispatcher = SharedDispatchers.feed,
                )
            client.afterFeedSampleAttempt = { sampleCommitted.countDown() }
            try {
                client.connect("key")
                socket.send("<mode id=\"GAME\"/>")
                assertTrue(sampleCommitted.await(10, TimeUnit.SECONDS), "the reader never processed the line")
                socket.endInput()
                withTimeout(5.seconds) { while (!socket.isClosed) delay(10.milliseconds) }
                withTimeout(5.seconds) { client.disconnected.first { it } }
                assertTrue(socket.isClosed, "a saturated publisher pool held the socket open")
                assertTrue(client.disconnected.value, "a saturated publisher pool left the close unpublished")
                assertTrue(reports.isEmpty(), "a publisher ran while its pool was saturated")
                release.countDown()
                withTimeout(10.seconds) { while (reports.isEmpty()) delay(10.milliseconds) }
            } finally {
                client.afterFeedSampleAttempt = null
                release.countDown()
                blockers.joinAll()
                close()
            }
        }

    @Test
    fun aParkedStallSinkDoesNotHoldTheConnectionOpen() =
        runBlocking {
            val entered = CountDownLatch(1)
            val release = CountDownLatch(1)
            FeedProfiling.enabled = true
            // Every stage is a stall, so the parse stall starts the publisher before dispatch arrives.
            FeedProfiling.stallThreshold = Duration.ZERO
            FeedProfiling.onStall = {
                // Park the dispatch sink only; the parse stall returns immediately.
                if (it.stage == "dispatch") {
                    entered.countDown()
                    release.await()
                }
            }
            val socket = IdleSocket()
            // One network worker: the read loop must still reach EOF while the sink is parked.
            val (client, close) = startClient(socket, ioDispatcher = Dispatchers.IO.limitedParallelism(1))
            try {
                client.connect("key")
                socket.send("<mode id=\"GAME\"/>")
                assertTrue(entered.await(10, TimeUnit.SECONDS), "the stall sink was never called")
                // Peer EOF while the sink is parked: teardown must not wait for the callback.
                socket.endInput()
                withTimeout(5.seconds) { client.disconnected.first { it } }
                assertTrue(socket.isClosed, "the parked stall sink held the socket open")
                assertTrue(client.disconnected.value, "a parked stall sink left the close unpublished")
                assertEquals(1L, release.count, "the socket closed only after the stall sink returned")
            } finally {
                release.countDown()
                close()
            }
        }

    @Test
    fun closeDoesNotPublishBeforeTheTransportCloseReturns() =
        runBlocking {
            val socket = IdleSocket()
            val (client, close) = startClient(socket)
            val atEof = CountDownLatch(1)
            val releaseEof = CountDownLatch(1)
            val closing = CountDownLatch(1)
            val releaseClose = CountDownLatch(1)
            val readLoopDisconnect = CountDownLatch(1)
            // Hold the read loop at its EOF without suspending, so close() alone claims teardown.
            socket.eofGate = {
                atEof.countDown()
                releaseEof.await()
            }
            // Hold the transport close open like a busy transport, after it reports itself closed.
            socket.closeGate = {
                closing.countDown()
                releaseClose.await()
            }
            client.afterDisconnectAttempt = { readLoopDisconnect.countDown() }
            var closingThread: Thread? = null
            try {
                client.connect("key")
                socket.endInput()
                assertTrue(atEof.await(10, TimeUnit.SECONDS), "the read loop never reached EOF")
                // close() claims teardown and parks on the transport close the read loop does not own.
                closingThread = thread { client.close() }
                assertTrue(closing.await(10, TimeUnit.SECONDS), "close() never reached the transport")
                withTimeout(5.seconds) { while (!socket.isClosed) delay(10.milliseconds) }
                // Release the read loop while the transport close is still held: it must find the
                // claim taken and retire without closing the transport or publishing completion.
                releaseEof.countDown()
                assertTrue(readLoopDisconnect.await(10, TimeUnit.SECONDS), "the read loop never reached its disconnect path")
                assertFalse(client.disconnected.value, "a losing disconnect path published before the transport close returned")
                releaseClose.countDown()
                closingThread.join(10_000)
                assertTrue(client.disconnected.value, "the close owner never published completion")
            } finally {
                releaseEof.countDown()
                releaseClose.countDown()
                client.afterDisconnectAttempt = null
                socket.eofGate = null
                socket.closeGate = null
                closingThread?.join(5_000)
                close()
            }
        }

    @Test
    fun disabledFeedEmitsNothing() =
        runBlocking {
            val reports = AtomicInteger()
            val stalls = AtomicInteger()
            FeedProfiling.enabled = false
            // Even a window and threshold that would report instantly must stay silent.
            FeedProfiling.reportInterval = Duration.ZERO
            FeedProfiling.stallThreshold = Duration.ZERO
            FeedProfiling.onReport = { reports.incrementAndGet() }
            FeedProfiling.onStall = { stalls.incrementAndGet() }

            val dispatcher = DrainableDispatcher()
            val (client, close) = startClient(ScriptedSocket(listOf("<mode id=\"GAME\"/>", "a goblin arrives")), ioDispatcher = dispatcher)
            try {
                client.connect("key")
                withTimeout(10.seconds) { client.disconnected.first { it } }
                // Run everything the client scheduled, so an eagerly launched publisher cannot sit
                // queued past the assertion and be cancelled by teardown unnoticed.
                dispatcher.awaitIdle()

                assertEquals(0, reports.get(), "a disabled feed reported")
                assertEquals(0, stalls.get(), "a disabled feed reported a stall")
                // Not even a timer may be scheduled while the profiler is off.
                assertEquals(0, client.feedTimerScheduleCount, "a disabled feed armed a timer")
                assertFalse(client.hasPendingFeedTimer, "a disabled feed left a timer pending")
                // The read loop committed no samples and started no publisher to drain them.
                assertEquals(0, client.committedFeedSampleCount, "a disabled feed committed a sample")
                assertFalse(client.feedPublisherStarted, "a disabled feed started a report publisher")
                // Not even the profiling resources may exist: no mutex, accumulator, or channels.
                assertFalse(client.feedResourcesAllocated, "a disabled feed allocated profiling resources")
            } finally {
                close()
                dispatcher.shutdown()
            }
        }

    @Test
    fun enablingProfilingOnALiveConnectionAllocatesOnItsFirstLine() =
        runBlocking {
            val reports = Collections.synchronizedList(mutableListOf<FeedProfileSnapshot>())
            FeedProfiling.enabled = false
            // Report on the first enabled line, so the test does not wait out a real window.
            FeedProfiling.reportInterval = Duration.ZERO
            FeedProfiling.onReport = { reports += it }
            val registry = RecordingWindowRegistry()
            val socket = IdleSocket()
            val (client, close) = startClient(socket, registry)
            try {
                client.connect("key")
                // The client starts in raw mode; this switches it to the protocol parser.
                socket.send("<mode id=\"GAME\"/>")
                // Read while profiling is off: it must create neither the resources nor a window.
                socket.send("a goblin arrives")
                withTimeout(10.seconds) {
                    while (registry.lines("main").none { "a goblin arrives" in it }) delay(10.milliseconds)
                }
                assertFalse(client.feedResourcesAllocated, "a disabled line allocated profiling resources")

                // Toggled on for a connection that is already reading: the next line allocates lazily.
                // Long enough that the production loop's own clock reads land above a microsecond.
                FeedProfiling.enabled = true
                socket.send("<pushBold/>bold text<popBold/>".repeat(200))
                withTimeout(10.seconds) { while (reports.isEmpty()) delay(10.milliseconds) }

                assertTrue(client.feedResourcesAllocated, "the first enabled line allocated nothing")
                assertEquals(1, reports.sumOf { it.lines }, "the enabled line was not measured")
                assertTrue(reports.any { it.avgParseUs > 0.0 }, "the enabled line carried no parse sample")
            } finally {
                close()
            }
        }

    @Test
    fun anIdleConnectionPublishesItsWindowAtTheDeadline() =
        runBlocking {
            val reports = Collections.synchronizedList(mutableListOf<FeedProfileSnapshot>())
            val reported = CountDownLatch(1)
            FeedProfiling.enabled = true
            // Long enough that the window completes only after the socket has gone quiet.
            FeedProfiling.reportInterval = 2.seconds
            FeedProfiling.onReport = {
                reports += it
                reported.countDown()
            }
            val socket = IdleSocket()
            val (client, close) = startClient(socket)
            try {
                val connectedAt = TimeSource.Monotonic.markNow()
                client.connect("key")
                // Land the first line mid-interval, so the producer is deliberately out of phase with
                // the connection start. A timer started on connect would tick at the wrong time for
                // this window; the window must publish at its own deadline.
                delay(FeedProfiling.reportInterval / 2)
                socket.send("<mode id=\"GAME\"/>")
                socket.send("a goblin arrives")
                // The read loop is blocked on an open socket with nothing more to read.
                assertTrue(reported.await(10, TimeUnit.SECONDS), "the idle connection never published its window")
                assertTrue(
                    connectedAt.elapsedNow() < FeedProfiling.reportInterval * 1.7,
                    "the report waited for a later tick instead of the window's own deadline",
                )
                assertFalse(socket.isClosed, "the report only arrived because the connection closed")
                assertEquals(2, reports.sumOf { it.lines }, "the completed window was not published")
            } finally {
                close()
            }
        }

    @Test
    fun aSlowReportSinkDoesNotStallTheFeed() =
        runBlocking {
            val entered = CountDownLatch(1)
            val release = CountDownLatch(1)
            val nextWindow = CountDownLatch(1)
            val calls = AtomicInteger()
            FeedProfiling.enabled = true
            // Long enough that the first lines are measured within their window, not published inline.
            FeedProfiling.reportInterval = 200.milliseconds
            FeedProfiling.onReport = {
                // Park only the first report, so a later window can report once this one returns.
                if (calls.incrementAndGet() == 1) {
                    entered.countDown()
                    release.await()
                } else {
                    nextWindow.countDown()
                }
            }
            val socket = IdleSocket()
            val registry = RecordingWindowRegistry()
            val (client, close) = startClient(socket, registry)
            try {
                client.connect("key")
                socket.send("<mode id=\"GAME\"/>")
                socket.send("first line")
                assertTrue(entered.await(10, TimeUnit.SECONDS), "the report sink was never called")
                // With the sink parked mid-report, the feed must still parse and dispatch the next line.
                socket.send("second line")
                withTimeout(5.seconds) {
                    while (registry.lines("main").none { "second line" in it }) delay(10.milliseconds)
                }
                // The line arrived while the sink was still parked, not after it returned.
                assertEquals(1L, release.count, "the sink was released before the next line arrived")
                release.countDown()
                // That line opened a window of its own. It must report at its own deadline with no
                // further line to nudge it, even though the previous callback was still running.
                assertTrue(nextWindow.await(10, TimeUnit.SECONDS), "the next window never reported")
            } finally {
                release.countDown()
                close()
            }
        }

    @Test
    fun anOverdueReportDoesNotStallTheFeed() =
        runBlocking {
            val entered = CountDownLatch(1)
            val release = CountDownLatch(1)
            FeedProfiling.enabled = true
            // A zero window puts every line past its deadline, so publication happens on the line.
            FeedProfiling.reportInterval = Duration.ZERO
            FeedProfiling.onReport = {
                entered.countDown()
                release.await()
            }
            val socket = IdleSocket()
            val registry = RecordingWindowRegistry()
            val (client, close) = startClient(socket, registry)
            try {
                client.connect("key")
                socket.send("<mode id=\"GAME\"/>")
                assertTrue(entered.await(10, TimeUnit.SECONDS), "the overdue report sink was never called")
                // The parked callback belongs to the previous line; the read loop already moved on.
                socket.send("second line")
                withTimeout(5.seconds) {
                    while (registry.lines("main").none { "second line" in it }) delay(10.milliseconds)
                }
                assertEquals(1L, release.count, "the sink was released before the next line arrived")
            } finally {
                release.countDown()
                close()
            }
        }

    @Test
    fun stoppingProfilingOrDisconnectingRetiresTheIdleTimer() =
        runBlocking {
            FeedProfiling.enabled = true
            // Long enough that only an explicit cancellation can retire the timer.
            FeedProfiling.reportInterval = 30.seconds
            FeedProfiling.onReport = { }
            FeedProfiling.onStall = { }

            // Stop: retiring the run must also retire the timer it armed.
            val stoppedSocket = IdleSocket()
            val (stopped, closeStopped) = startClient(stoppedSocket)
            try {
                stopped.connect("key")
                stoppedSocket.send("<mode id=\"GAME\"/>")
                withTimeout(5.seconds) { while (stopped.feedTimerScheduleCount == 0) delay(10.milliseconds) }
                assertTrue(stopped.hasPendingFeedTimer, "the idle window never armed its timer")
                FeedProfiling.enabled = false
                withTimeout(5.seconds) { while (stopped.hasPendingFeedTimer) delay(10.milliseconds) }
                assertFalse(stopped.hasPendingFeedTimer, "Stop left the feed timer armed")
            } finally {
                closeStopped()
            }

            // Disconnect: ending the connection must retire its timer too.
            FeedProfiling.enabled = true
            val disconnectedSocket = IdleSocket()
            val (disconnected, closeDisconnected) = startClient(disconnectedSocket)
            try {
                disconnected.connect("key")
                disconnectedSocket.send("<mode id=\"GAME\"/>")
                withTimeout(5.seconds) { while (disconnected.feedTimerScheduleCount == 0) delay(10.milliseconds) }
                assertTrue(disconnected.hasPendingFeedTimer, "the idle window never armed its timer")
                disconnected.disconnect()
                withTimeout(5.seconds) { while (disconnected.hasPendingFeedTimer) delay(10.milliseconds) }
                assertFalse(disconnected.hasPendingFeedTimer, "disconnect left the feed timer armed")
            } finally {
                closeDisconnected()
            }
        }

    @Test
    fun disconnectRetiresTheTimerWhileDispatchIsHeld() =
        runBlocking {
            val blockedLine = "a goblin held in dispatch"
            FeedProfiling.enabled = true
            // Long enough that only an explicit cancellation can retire the timer.
            FeedProfiling.reportInterval = 30.seconds
            FeedProfiling.onReport = { }
            FeedProfiling.onStall = { }
            val entered = CountDownLatch(1)
            val release = CountDownLatch(1)
            val socket = IdleSocket()
            val (client, close) = startClient(socket, BlockingWindowRegistry(blockedLine, entered, release))
            try {
                client.connect("key")
                socket.send("<mode id=\"GAME\"/>")
                withTimeout(5.seconds) { while (client.feedTimerScheduleCount == 0) delay(10.milliseconds) }
                assertTrue(client.hasPendingFeedTimer, "the idle window never armed its timer")
                socket.send(blockedLine)
                assertTrue(entered.await(10, TimeUnit.SECONDS), "the line never reached dispatch")

                val scheduled = client.feedTimerScheduleCount
                client.disconnect()
                // Disconnect must retire the timer now, without waiting for the held read loop to unwind.
                assertFalse(client.hasPendingFeedTimer, "disconnect left the timer armed while dispatch was held")
                // Hold the checks below until the read loop has finished its own disconnect path.
                val loopExited = CountDownLatch(1)
                client.afterDisconnectAttempt = { loopExited.countDown() }
                release.countDown()
                assertTrue(loopExited.await(10, TimeUnit.SECONDS), "the read loop never finished its disconnect path")
                assertEquals(scheduled, client.feedTimerScheduleCount, "a timer was armed after disconnect")
                assertFalse(client.hasPendingFeedTimer, "a timer stayed armed after disconnect")
            } finally {
                release.countDown()
                client.afterDisconnectAttempt = null
                close()
            }
        }

    @Test
    fun aRetiredSampleDoesNotLogOrPublishItsDispatchStall() =
        runBlocking {
            val logged = AtomicInteger()
            val stalls = AtomicInteger()
            val loopExited = CountDownLatch(1)
            FeedProfiling.enabled = true
            // Long enough that only the explicit disconnect retires this run.
            FeedProfiling.reportInterval = 30.seconds
            // Every dispatch duration qualifies, so retirement is the only reason to stay silent.
            FeedProfiling.stallThreshold = Duration.ZERO
            FeedProfiling.onReport = { }
            // The parse stage's own stall is unrelated; only the dispatch stall must stay silent.
            FeedProfiling.onStall = { if (it.stage == "dispatch") stalls.incrementAndGet() }
            val savedWriters = Logger.config.logWriterList
            Logger.setLogWriters(
                object : LogWriter() {
                    override fun log(
                        severity: Severity,
                        message: String,
                        tag: String,
                        throwable: Throwable?,
                    ) {
                        if (tag == "WraythFeed" && "STALL dispatch" in message) logged.incrementAndGet()
                    }
                },
            )
            val socket = IdleSocket()
            val (client, close) = startClient(socket)
            // Retire after the sample commits but before its dispatch stall checks retirement.
            client.afterFeedSampleAttempt = { client.disconnect() }
            client.afterDisconnectAttempt = { loopExited.countDown() }
            try {
                client.connect("key")
                socket.send("<mode id=\"GAME\"/>")
                assertTrue(loopExited.await(10, TimeUnit.SECONDS), "the read loop never finished its disconnect path")
                assertEquals(1, client.committedFeedSampleCount, "the sample never committed before retirement")
                assertEquals(0, logged.get(), "a committed sample logged a stall after retirement")
                assertEquals(0, stalls.get(), "a committed sample published a stall after retirement")
            } finally {
                client.afterFeedSampleAttempt = null
                client.afterDisconnectAttempt = null
                Logger.setLogWriters(savedWriters)
                close()
            }
        }

    @Test
    fun aStallRetiredWhileLoggingDoesNotPublish() =
        runBlocking {
            val logged = AtomicInteger()
            val stalls = AtomicInteger()
            val loopExited = CountDownLatch(1)
            val drained = CountDownLatch(1)
            FeedProfiling.enabled = true
            FeedProfiling.reportInterval = 30.seconds
            FeedProfiling.stallThreshold = Duration.ZERO
            FeedProfiling.onReport = { }
            FeedProfiling.onStall = { stalls.incrementAndGet() }
            lateinit var client: WraythClient
            val savedWriters = Logger.config.logWriterList
            Logger.setLogWriters(
                object : LogWriter() {
                    override fun log(
                        severity: Severity,
                        message: String,
                        tag: String,
                        throwable: Throwable?,
                    ) {
                        if (tag != "WraythFeed" || "STALL" !in message) return
                        logged.incrementAndGet()
                        // Retire after the stall's first guard but while its log line is being written.
                        if (logged.get() == 1) client.disconnect()
                    }
                },
            )
            val socket = IdleSocket()
            val (started, close) = startClient(socket)
            client = started
            client.afterDisconnectAttempt = { loopExited.countDown() }
            client.afterFeedStallPublisherFinished = { drained.countDown() }
            try {
                client.connect("key")
                socket.send("<mode id=\"GAME\"/>")
                assertTrue(loopExited.await(10, TimeUnit.SECONDS), "the read loop never finished its disconnect path")
                assertTrue(drained.await(10, TimeUnit.SECONDS), "the stall publisher never drained after disconnect")
                assertEquals(1, logged.get(), "the stall was never logged")
                assertEquals(0, stalls.get(), "a stall retired during logging was published")
            } finally {
                client.afterDisconnectAttempt = null
                client.afterFeedStallPublisherFinished = null
                Logger.setLogWriters(savedWriters)
                close()
            }
        }

    @Test
    fun disconnectIsPublishedAfterTheCloseAttempt() =
        runBlocking {
            val socket = IdleSocket()
            val (client, close) = startClient(socket)
            var publishedAtClose: Boolean? = null
            // The explicit disconnect owns the close; the read loop must not report its completion.
            socket.onClose = { publishedAtClose = client.disconnected.value }
            try {
                client.connect("key")
                client.disconnect()
                // Observers tear down on `disconnected`; the next step of teardown must find the
                // socket already released, and nothing may see the flag before close is attempted.
                assertEquals(false, publishedAtClose, "disconnected was published before the socket close attempt")
                withTimeout(10.seconds) { client.disconnected.first { it } }
                assertTrue(socket.isClosed, "the socket was never closed")
            } finally {
                socket.onClose = null
                close()
            }
        }

    @Test
    fun theReadLoopDoesNotPublishWhileTheCloseOwnerIsClosing() =
        runBlocking {
            val registry = RecordingWindowRegistry()
            val socket = IdleSocket()
            val (client, close) = startClient(socket, registry)
            val closing = CountDownLatch(1)
            val release = CountDownLatch(1)
            val loopExited = CountDownLatch(1)
            // The first close reports itself closed, then holds teardown open like a busy transport.
            socket.closeGate = {
                closing.countDown()
                release.await()
            }
            client.afterDisconnectAttempt = { loopExited.countDown() }
            var disconnecting: Thread? = null
            try {
                client.connect("key")
                disconnecting = thread { client.disconnect() }
                assertTrue(closing.await(10, TimeUnit.SECONDS), "the first close never started")
                // The read loop wakes on the closed transport and finds the close already owned; wait
                // for it to finish that path instead of assuming it got there within a fixed delay.
                assertTrue(loopExited.await(10, TimeUnit.SECONDS), "the read loop never finished its disconnect path")
                assertFalse(client.disconnected.value, "a racing read loop published disconnected before close returned")
                assertEquals(
                    0,
                    registry.lines("main").count { "Connection closed by server." in it },
                    "the read loop announced a close it did not own",
                )
                release.countDown()
                disconnecting.join(10_000)
                withTimeout(10.seconds) { client.disconnected.first { it } }
                withTimeout(10.seconds) {
                    while (registry.lines("main").none { "Closed connection to server." in it }) delay(10.milliseconds)
                }
                // The local close announces itself; the read loop's server-close notice never appears.
                assertEquals(1, registry.lines("main").count { "Closed connection to server." in it })
                assertEquals(0, registry.lines("main").count { "Connection closed by server." in it })
                assertTrue(client.disconnected.value, "the close owner never published completion")
            } finally {
                release.countDown()
                client.afterDisconnectAttempt = null
                socket.closeGate = null
                disconnecting?.join(5_000)
                close()
            }
        }

    @Test
    fun aBlockedServerCloseNoticeDoesNotHoldTheTransportOpen() =
        runBlocking {
            val entered = CountDownLatch(1)
            val release = CountDownLatch(1)
            // Hold the read loop's server-close notice mid-append, where a full stream queue would.
            val registry = BlockingWindowRegistry("Connection closed by server.", entered, release)
            val socket = IdleSocket()
            val (client, close) = startClient(socket, registry)
            try {
                client.connect("key")
                socket.endInput()
                assertTrue(entered.await(10, TimeUnit.SECONDS), "the server-close notice was never blocked")
                // The read loop already claimed the disconnect and released the transport before its
                // notice parked. Assert that now, before any explicit disconnect could close it for us.
                assertTrue(socket.isClosed, "a blocked server-close notice held the transport open")
                assertTrue(client.disconnected.value, "a blocked server-close notice left the close unpublished")
            } finally {
                release.countDown()
                close()
            }
        }

    @Test
    fun closeRetiresFeedSamplesBeforeCancellingTheScope() =
        runBlocking {
            val stalls = Collections.synchronizedList(mutableListOf<FeedStallEvent>())
            val entered = CountDownLatch(1)
            val release = CountDownLatch(1)
            val resumed = CountDownLatch(1)
            FeedProfiling.enabled = true
            // Long enough that only the parked line's own sample is at stake.
            FeedProfiling.reportInterval = 30.seconds
            FeedProfiling.stallThreshold = Duration.ZERO
            FeedProfiling.onStall = { stalls += it }
            val socket = IdleSocket()
            val (client, close) = startClient(socket)
            // Park the read loop inside its sample commit, where scope cancellation cannot reach it.
            client.beforeFeedSampleCommit = {
                entered.countDown()
                release.await()
            }
            try {
                client.connect("key")
                socket.send("<mode id=\"GAME\"/>")
                assertTrue(entered.await(10, TimeUnit.SECONDS), "the read loop never entered the sample commit")
                client.close()
                client.afterFeedSampleAttempt = { resumed.countDown() }
                release.countDown()
                assertTrue(resumed.await(10, TimeUnit.SECONDS), "the read loop never left the commit gate")
                assertEquals(0, client.committedFeedSampleCount, "close() let a parked read loop commit its sample")
                assertTrue(
                    stalls.none { it.stage == "dispatch" },
                    "close() let a parked read loop publish a dispatch stall",
                )
            } finally {
                client.beforeFeedSampleCommit = null
                client.afterFeedSampleAttempt = null
                release.countDown()
                close()
            }
        }

    @Test
    fun aDispatchStallIsStampedWhenDispatchEnds() =
        runBlocking {
            // Completed from a background thread; awaiting carries the payload, so no list iteration.
            val dispatchStall = CompletableDeferred<FeedStallEvent>()
            FeedProfiling.enabled = true
            FeedProfiling.reportInterval = Duration.ZERO
            FeedProfiling.stallThreshold = Duration.ZERO
            FeedProfiling.onStall = { if (it.stage == "dispatch") dispatchStall.complete(it) }
            val socket = IdleSocket()
            val (client, close) = startClient(socket)
            // The cutoff sits between dispatch ending and the commit finishing: a stall stamped only
            // after the commit can never precede it, while one stamped at stage end always does.
            val commitEndedAt = AtomicReference<Instant>()
            try {
                // Hold the sample's commit so a timestamp read after it lands visibly later.
                client.beforeFeedSampleCommit = {
                    Thread.sleep(100)
                    commitEndedAt.set(Clock.System.now())
                }
                client.connect("key")
                socket.send("<mode id=\"GAME\"/>")
                val stall = withTimeout(10.seconds) { dispatchStall.await() }
                assertTrue(
                    Instant.parse(stall.timestamp) < commitEndedAt.get(),
                    "the dispatch stall was stamped after the commit wait instead of when dispatch ended",
                )
            } finally {
                client.beforeFeedSampleCommit = null
                close()
            }
        }

    @Test
    fun disconnectDuringTimerInstallLeavesNoTimer() =
        runBlocking {
            val reports = AtomicInteger()
            val installing = CountDownLatch(1)
            val release = CountDownLatch(1)
            val resumed = CountDownLatch(1)
            FeedProfiling.enabled = true
            // Long enough that only the armed timer could report.
            FeedProfiling.reportInterval = 30.seconds
            FeedProfiling.onReport = { reports.incrementAndGet() }
            val socket = IdleSocket()
            val (client, close) = startClient(socket)
            client.beforeFeedTimerInstall = {
                installing.countDown()
                release.await()
            }
            try {
                client.connect("key")
                socket.send("<mode id=\"GAME\"/>")
                assertTrue(installing.await(10, TimeUnit.SECONDS), "the timer was never armed")
                // Disconnect while registration is paused before the job is installed.
                client.disconnect()
                client.afterFeedTimerInstallAttempt = { resumed.countDown() }
                release.countDown()
                // The read loop now resumes and finishes its install attempt, which must install nothing.
                assertTrue(resumed.await(10, TimeUnit.SECONDS), "the read loop never resumed past registration")
                assertFalse(client.hasPendingFeedTimer, "disconnect left a timer registered")
                assertEquals(0, client.feedTimerScheduleCount, "a retired client scheduled a timer")
                assertEquals(0, reports.get(), "a report escaped after disconnect")
            } finally {
                release.countDown()
                client.beforeFeedTimerInstall = null
                client.afterFeedTimerInstallAttempt = null
                close()
            }
        }

    @Test
    fun aReportQueuedBeforeStopDoesNotLogOrPublish() =
        runBlocking {
            val calls = AtomicInteger()
            val logged = AtomicInteger()
            val secondQueued = CountDownLatch(1)
            val handled = CountDownLatch(2)
            val entered = CountDownLatch(1)
            val release = CountDownLatch(1)
            val published = Collections.synchronizedList(mutableListOf<FeedProfileSnapshot>())
            val secondLine = "a second line"
            FeedProfiling.enabled = true
            // A zero window puts both lines' reports in flight before the sink returns.
            FeedProfiling.reportInterval = Duration.ZERO
            FeedProfiling.stallThreshold = Duration.ZERO
            FeedProfiling.onReport = { snapshot ->
                published += snapshot
                if (calls.incrementAndGet() == 1) {
                    entered.countDown()
                    release.await()
                }
            }
            FeedProfiling.onStall = {
                // The overdue path queues the line's report before it publishes its dispatch stall.
                if (it.stage == "dispatch" && it.detail.startsWith("chars=${secondLine.length} ")) secondQueued.countDown()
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
                        if (tag == "WraythFeed" && " lines/" in message) logged.incrementAndGet()
                    }
                },
            )
            val socket = IdleSocket()
            val (client, close) = startClient(socket)
            client.afterFeedReportHandled = { handled.countDown() }
            try {
                client.connect("key")
                socket.send("<mode id=\"GAME\"/>")
                assertTrue(entered.await(10, TimeUnit.SECONDS), "the report sink was never called")
                socket.send(secondLine)
                assertTrue(secondQueued.await(10, TimeUnit.SECONDS), "the second report was never queued")
                // Stop while the second payload waits behind the parked first.
                FeedProfiling.enabled = false
                release.countDown()
                // Profiling stays off until the publisher has handled both payloads: a guard that
                // only drops stale reports after a restart cannot satisfy this drain signal.
                assertTrue(handled.await(10, TimeUnit.SECONDS), "the publisher never drained past the stale payload")
                assertEquals(1, calls.get(), "a report queued before Stop reached the sink")
                assertFalse(published.any { it.chars == secondLine.length.toLong() }, "a report queued before Stop was published")
                assertEquals(1, logged.get(), "a report queued before Stop was logged after it")
            } finally {
                client.afterFeedReportHandled = null
                release.countDown()
                Logger.setLogWriters(savedWriters)
                close()
            }
        }

    @Test
    fun closeStopsReportsQueuedBehindABlockedPublisher() =
        runBlocking {
            val calls = AtomicInteger()
            val logged = AtomicInteger()
            val secondQueued = CountDownLatch(1)
            val finished = CountDownLatch(1)
            val entered = CountDownLatch(1)
            val release = CountDownLatch(1)
            val secondLine = "a second line"
            FeedProfiling.enabled = true
            // A zero window puts the second line's report in the publisher's queue while the first parks.
            FeedProfiling.reportInterval = Duration.ZERO
            FeedProfiling.stallThreshold = Duration.ZERO
            FeedProfiling.onReport = {
                if (calls.incrementAndGet() == 1) {
                    entered.countDown()
                    release.await()
                }
            }
            FeedProfiling.onStall = {
                // The overdue path queues the line's report before it publishes its dispatch stall.
                if (it.stage == "dispatch" && it.detail.startsWith("chars=${secondLine.length} ")) secondQueued.countDown()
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
                        if (tag == "WraythFeed" && " lines/" in message) logged.incrementAndGet()
                    }
                },
            )
            val socket = IdleSocket()
            val (client, close) = startClient(socket)
            client.afterFeedPublisherFinished = { finished.countDown() }
            try {
                client.connect("key")
                socket.send("<mode id=\"GAME\"/>")
                assertTrue(entered.await(10, TimeUnit.SECONDS), "the report sink was never called")
                socket.send(secondLine)
                assertTrue(secondQueued.await(10, TimeUnit.SECONDS), "the second report was never queued")
                // Close cancels the publisher while its sink is parked; profiling stays on throughout.
                client.close()
                assertTrue(FeedProfiling.enabled, "the test only proves the client's own retirement when profiling stays on")
                release.countDown()
                assertTrue(finished.await(10, TimeUnit.SECONDS), "the publisher never finished after close")
                assertEquals(1, calls.get(), "a report buffered when close() ran still reached the sink")
                assertEquals(1, logged.get(), "a report buffered when close() ran was logged after it")
            } finally {
                client.afterFeedPublisherFinished = null
                release.countDown()
                Logger.setLogWriters(savedWriters)
                close()
            }
        }

    @Test
    fun disconnectRetiresAReportQueuedBehindABlockedPublisher() =
        runBlocking {
            val calls = AtomicInteger()
            val logged = AtomicInteger()
            val secondQueued = CountDownLatch(1)
            val finished = CountDownLatch(1)
            val entered = CountDownLatch(1)
            val release = CountDownLatch(1)
            val dispatchEntered = CountDownLatch(1)
            val releaseDispatch = CountDownLatch(1)
            val secondLine = "a second line"
            val blockedLine = "a goblin blocks the dispatch"
            FeedProfiling.enabled = true
            // A zero window puts both reports in flight before the parked sink returns.
            FeedProfiling.reportInterval = Duration.ZERO
            FeedProfiling.stallThreshold = Duration.ZERO
            FeedProfiling.onReport = {
                if (calls.incrementAndGet() == 1) {
                    entered.countDown()
                    release.await()
                }
            }
            FeedProfiling.onStall = {
                // The overdue path queues the line's report before it publishes its dispatch stall.
                if (it.stage == "dispatch" && it.detail.startsWith("chars=${secondLine.length} ")) secondQueued.countDown()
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
                        if (tag == "WraythFeed" && " lines/" in message) logged.incrementAndGet()
                    }
                },
            )
            val socket = IdleSocket()
            val (client, close) =
                startClient(socket, BlockingWindowRegistry(blockedLine, dispatchEntered, releaseDispatch))
            client.afterFeedPublisherFinished = { finished.countDown() }
            try {
                client.connect("key")
                socket.send("<mode id=\"GAME\"/>")
                assertTrue(entered.await(10, TimeUnit.SECONDS), "the report sink was never called")
                socket.send(secondLine)
                assertTrue(secondQueued.await(10, TimeUnit.SECONDS), "the second report was never queued")
                // Hold the read loop inside dispatch, so it cannot exit or close the publishers itself.
                socket.send(blockedLine)
                assertTrue(dispatchEntered.await(10, TimeUnit.SECONDS), "the read loop never reached dispatch")

                // Explicit disconnect retires both publishers immediately; profiling stays on, so only
                // the client's own locallyClosed guard can stop the queued report.
                client.disconnect()
                assertTrue(FeedProfiling.enabled, "the test only proves the client's own retirement when profiling stays on")
                release.countDown()
                assertTrue(finished.await(10, TimeUnit.SECONDS), "the report publisher outlived disconnect()")
                assertEquals(1, calls.get(), "a report queued when disconnect() ran still reached the sink")
                assertEquals(1, logged.get(), "a report queued when disconnect() ran was logged after it")
            } finally {
                client.afterFeedPublisherFinished = null
                release.countDown()
                releaseDispatch.countDown()
                Logger.setLogWriters(savedWriters)
                close()
            }
        }

    @Test
    fun disconnectFinishesAnIdleReportPublisherBeforeTheReadLoopExits() =
        runBlocking {
            val handled = CountDownLatch(1)
            val finished = CountDownLatch(1)
            val dispatchEntered = CountDownLatch(1)
            val releaseDispatch = CountDownLatch(1)
            val blockedLine = "a goblin blocks the dispatch"
            FeedProfiling.enabled = true
            // Each line reports, so a publisher starts; its sink returns, leaving it parked idle.
            FeedProfiling.reportInterval = Duration.ZERO
            FeedProfiling.onReport = {}
            val socket = IdleSocket()
            val (client, close) =
                startClient(socket, BlockingWindowRegistry(blockedLine, dispatchEntered, releaseDispatch))
            client.afterFeedReportHandled = { handled.countDown() }
            client.afterFeedPublisherFinished = { finished.countDown() }
            try {
                client.connect("key")
                socket.send("<mode id=\"GAME\"/>")
                assertTrue(handled.await(10, TimeUnit.SECONDS), "the report publisher never handled a report")
                // Its report channel is empty now; the read loop is the only remaining owner that
                // could close it, so hold the loop in dispatch and leave disconnect() to retire it.
                socket.send(blockedLine)
                assertTrue(dispatchEntered.await(10, TimeUnit.SECONDS), "the read loop never reached dispatch")

                client.disconnect()
                // The read loop still cannot exit or close the handoff itself: only disconnect's own
                // retirement can end an otherwise idle publisher, and it must do so before returning
                // the connection to the caller.
                assertTrue(finished.await(10, TimeUnit.SECONDS), "disconnect() left an idle report publisher running")
                assertTrue(FeedProfiling.enabled, "the test only proves the client's own retirement when profiling stays on")
            } finally {
                client.afterFeedReportHandled = null
                client.afterFeedPublisherFinished = null
                releaseDispatch.countDown()
                close()
            }
        }

    @Test
    fun aPendingSampleDoesNotCommitAfterRetirement() =
        runBlocking {
            val reports = AtomicInteger()
            val entered = CountDownLatch(1)
            val release = CountDownLatch(1)
            val attemptFinished = CountDownLatch(1)
            FeedProfiling.enabled = true
            // A zero window would report the pending sample the moment it committed.
            FeedProfiling.reportInterval = Duration.ZERO
            FeedProfiling.onReport = { reports.incrementAndGet() }
            val socket = IdleSocket()
            val (client, close) = startClient(socket)
            try {
                client.connect("key")
                socket.send("<mode id=\"GAME\"/>")
                // Let the mode line's own sample commit and report before gating the next one.
                withTimeout(10.seconds) { while (reports.get() == 0) delay(10.milliseconds) }
                client.beforeFeedSampleCommit = {
                    entered.countDown()
                    release.await()
                }
                socket.send("a goblin arrives in the retired line")
                assertTrue(entered.await(10, TimeUnit.SECONDS), "the sample never reached its commit gate")
                // Retire the read loop while its pending sample waits to commit.
                client.disconnect()
                client.afterFeedSampleAttempt = { attemptFinished.countDown() }
                release.countDown()
                assertTrue(attemptFinished.await(10, TimeUnit.SECONDS), "the read loop never finished the sample")
                // The commit guard's own effect: the retired sample must not enter the accumulator.
                assertEquals(1, client.committedFeedSampleCount, "a sample committed after retirement")
            } finally {
                release.countDown()
                client.beforeFeedSampleCommit = null
                client.afterFeedSampleAttempt = null
                close()
            }
        }

    @Test
    fun aDelayedTimerStartKeepsTheWindowDeadline() =
        runBlocking {
            val reported = CountDownLatch(1)
            FeedProfiling.enabled = true
            // Long enough that the deadline is far from the arming line.
            FeedProfiling.reportInterval = 2.seconds
            FeedProfiling.onReport = { reported.countDown() }
            val socket = IdleSocket()
            val (client, close) = startClient(socket)
            // The timer itself starts late, as it would under a busy dispatcher.
            client.beforeFeedTimerWait = { delay(FeedProfiling.reportInterval * 0.6) }
            try {
                client.connect("key")
                val startedAt = TimeSource.Monotonic.markNow()
                socket.send("<mode id=\"GAME\"/>")
                assertTrue(reported.await(10, TimeUnit.SECONDS), "the idle window never reported")
                // The late start may eat into the wait, but it must not push the deadline out.
                assertTrue(
                    startedAt.elapsedNow() < FeedProfiling.reportInterval * 1.5,
                    "the timer's startup delay shifted the window's deadline",
                )
                assertFalse(socket.isClosed, "the report only arrived because the connection closed")
            } finally {
                client.beforeFeedTimerWait = null
                close()
            }
        }

    @Test
    fun aLongerReportIntervalExtendsAnIdleWindow() =
        runBlocking {
            val reported = CompletableDeferred<FeedProfileSnapshot>()
            FeedProfiling.enabled = true
            FeedProfiling.reportInterval = 200.milliseconds
            FeedProfiling.onReport = { reported.complete(it) }
            val socket = IdleSocket()
            val (client, close) = startClient(socket)
            try {
                client.connect("key")
                socket.send("<mode id=\"GAME\"/>")
                // The window is armed for its original 200ms deadline before the interval grows.
                withTimeout(5.seconds) { while (client.feedTimerScheduleCount == 0) delay(10.milliseconds) }
                FeedProfiling.reportInterval = 700.milliseconds
                // No further input: the armed timer itself must wait out the extended deadline.
                val snapshot = withTimeout(10.seconds) { reported.await() }
                assertTrue(
                    snapshot.windowMs >= 700,
                    "the report published before the extended deadline: ${snapshot.windowMs}ms",
                )
                assertFalse(socket.isClosed, "the report only arrived because the connection closed")
            } finally {
                close()
            }
        }

    @Test
    fun aRejectedOverdueTakeReArmsItsWindow() =
        runBlocking {
            val reports = Collections.synchronizedList(mutableListOf<FeedProfileSnapshot>())
            val rearmed = CompletableDeferred<FeedProfileSnapshot>()
            val dispatchEntered = CountDownLatch(1)
            val releaseDispatch = CountDownLatch(1)
            val timerGate = CompletableDeferred<Unit>()
            val blockedLine = "a goblin blocks the dispatch"
            FeedProfiling.enabled = true
            FeedProfiling.reportInterval = 300.milliseconds
            FeedProfiling.onReport = {
                reports += it
                if (reports.size == 2) rearmed.complete(it)
            }
            val socket = IdleSocket()
            val (client, close) =
                startClient(socket, BlockingWindowRegistry(blockedLine, dispatchEntered, releaseDispatch))
            try {
                // Park the window's own timer, so only the read loop can decide a window is overdue.
                client.beforeFeedTimerWait = { timerGate.await() }
                client.connect("key")
                socket.send("<mode id=\"GAME\"/>")
                withTimeout(5.seconds) { while (client.feedTimerScheduleCount == 0) delay(10.milliseconds) }
                // This line parses early in the window, then its dispatch is held past that window's
                // deadline and another interval after it.
                socket.send(blockedLine)
                assertTrue(dispatchEntered.await(10, TimeUnit.SECONDS), "the read loop never reached the blocked dispatch")
                delay(650.milliseconds)
                // Extend the interval between the read loop's overdue decision and its take, so the
                // take rejects the new window on the longer deadline and must re-arm it.
                client.afterFeedSampleAttempt = { FeedProfiling.reportInterval = 700.milliseconds }
                releaseDispatch.countDown()
                withTimeout(5.seconds) { while (client.feedTimerScheduleCount < 2) delay(10.milliseconds) }
                timerGate.complete(Unit)
                // No further input: the re-armed timer itself must wait out the extended deadline.
                val snapshot = withTimeout(10.seconds) { rearmed.await() }
                assertEquals(1, reports[0].lines, "the expired window absorbed the late sample")
                assertEquals(1, snapshot.lines)
                assertTrue(
                    snapshot.windowMs >= 700,
                    "the report published before the extended deadline: ${snapshot.windowMs}ms",
                )
                assertFalse(socket.isClosed, "the report only arrived because the connection closed")
            } finally {
                releaseDispatch.countDown()
                client.beforeFeedTimerWait = null
                client.afterFeedSampleAttempt = null
                timerGate.complete(Unit)
                close()
            }
        }

    @Test
    fun aPeerEofPublishesAWindowItsParkedTimerCouldNot() =
        runBlocking {
            val reported = CompletableDeferred<FeedProfileSnapshot>()
            val reportCount = AtomicInteger()
            val timerStarted = CountDownLatch(1)
            val timerGate = CompletableDeferred<Unit>()
            FeedProfiling.enabled = true
            // Effectively unbounded: the first line must arm a timer, never be reported inline,
            // however long a slow first parse or dispatch takes.
            FeedProfiling.reportInterval = 30.seconds
            FeedProfiling.onReport = {
                reportCount.incrementAndGet()
                reported.complete(it)
            }
            val socket = IdleSocket()
            // One network worker: the timer parks while the read loop still reaches peer EOF.
            val (client, close) = startClient(socket, ioDispatcher = Dispatchers.IO.limitedParallelism(1))
            try {
                // Hold the window's own timer past its deadline, so only the EOF path can resolve it.
                client.beforeFeedTimerWait = {
                    timerStarted.countDown()
                    timerGate.await()
                }
                client.connect("key")
                socket.send("<mode id=\"GAME\"/>")
                assertTrue(timerStarted.await(10, TimeUnit.SECONDS), "the window timer never started")
                // Now that the timer has reached the gate, shorten the interval so the window it
                // holds becomes overdue while its timer stays parked.
                FeedProfiling.reportInterval = 300.milliseconds
                // The window opened at or before the timer started, so this covers its deadline.
                delay(350.milliseconds)
                // Peer EOF ends the read loop before the parked timer can publish anything.
                socket.endInput()
                withTimeout(5.seconds) { client.disconnected.first { it } }
                // The overdue window must have been handed off, not discarded with the timer.
                val snapshot = withTimeout(5.seconds) { reported.await() }
                assertEquals(1, snapshot.lines, "the overdue window was not handed off on EOF")
                assertTrue(
                    snapshot.windowMs >= FeedProfiling.reportInterval.inWholeMilliseconds,
                    "the report did not cover the overdue window: ${snapshot.windowMs}ms",
                )
                // Release the held timer; teardown retired it, so the window cannot publish twice.
                timerGate.complete(Unit)
                delay(100.milliseconds)
                assertEquals(1, reportCount.get(), "the retired timer published a duplicate report")
            } finally {
                client.beforeFeedTimerWait = null
                timerGate.complete(Unit)
                close()
            }
        }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun anInFlightLineDoesNotBackdateTheNextWindow() =
        runBlocking {
            val scheduler = TestCoroutineScheduler()
            val timerDispatcher = StandardTestDispatcher(scheduler)
            val firstReport = CompletableDeferred<FeedProfileSnapshot>()
            val secondReport = CompletableDeferred<FeedProfileSnapshot>()
            val dispatchEntered = CountDownLatch(1)
            val releaseDispatch = CountDownLatch(1)
            val timerArms = AtomicInteger()
            val blockedLine = "a goblin blocks the dispatch"
            FeedProfiling.enabled = true
            FeedProfiling.reportInterval = 1.seconds
            FeedProfiling.onReport = { snapshot ->
                if (!firstReport.isCompleted) firstReport.complete(snapshot) else secondReport.complete(snapshot)
            }
            val socket = IdleSocket()
            val (client, close) =
                startClient(
                    socket,
                    BlockingWindowRegistry(blockedLine, dispatchEntered, releaseDispatch),
                    // The publisher runs on the same virtual scheduler as the timer, so a deadline
                    // assertion cannot miss a report still queued on a real dispatcher.
                    feedPublisherDispatcher = timerDispatcher,
                    feedTimeSource = scheduler.timeSource,
                    feedTimerDispatcher = timerDispatcher,
                )
            try {
                // A lazy job is active before its first dispatch is queued, so count installs,
                // which run after job.start() has handed the timer body to the scheduler.
                client.afterFeedTimerInstallAttempt = { timerArms.incrementAndGet() }
                client.connect("key")
                // The first line opens the window at the scheduler's origin and arms its timer.
                socket.send("<mode id=\"GAME\"/>")
                withTimeout(5.seconds) {
                    while (timerArms.get() < 1) {
                        scheduler.runCurrent()
                        delay(5.milliseconds)
                    }
                }
                // Let the armed timer reach its wait and register the virtual deadline.
                scheduler.runCurrent()
                // This line parses early in the window, then its dispatch spans the cutoff.
                socket.send(blockedLine)
                assertTrue(dispatchEntered.await(10, TimeUnit.SECONDS), "the read loop never reached the blocked dispatch")
                // Advance the virtual clock past the first window's cutoff; the timer publishes it
                // while the line is still dispatching, so callback delivery latency cannot move it.
                scheduler.advanceTimeBy(FeedProfiling.reportInterval.inWholeMilliseconds + 100)
                scheduler.runCurrent()
                val first = withTimeout(10.seconds) { firstReport.await() }
                assertEquals(1, first.lines, "the first window did not publish on its cutoff")
                // Only now let the in-flight line finish. It completes 100ms after the cutoff, so a
                // regression that reopens the next window at dispatch completion would move its
                // deadline and fail the assertion below.
                releaseDispatch.countDown()
                withTimeout(5.seconds) {
                    while (client.committedFeedSampleCount < 2 || timerArms.get() < 2) {
                        scheduler.runCurrent()
                        delay(5.milliseconds)
                    }
                }
                // Let the second timer register its deadline before virtual time moves again.
                scheduler.runCurrent()
                // The next window opened at the first cutoff, 100ms before the in-flight line
                // completed, so its deadline is one interval after that cutoff.
                val secondCutoff = FeedProfiling.reportInterval.inWholeMilliseconds * 2
                scheduler.advanceTimeBy(secondCutoff - 1 - scheduler.currentTime)
                scheduler.runCurrent()
                assertFalse(secondReport.isCompleted, "the next window published before its deadline")
                // At the cutoff it must fire, with the in-flight line and a full window.
                scheduler.advanceTimeBy(1)
                scheduler.runCurrent()
                val second = withTimeout(10.seconds) { secondReport.await() }
                assertEquals(1, second.lines, "the in-flight line belongs to the next window")
                assertTrue(
                    second.windowMs >= FeedProfiling.reportInterval.inWholeMilliseconds,
                    "the next window reported before a full interval: ${second.windowMs}ms",
                )
                assertFalse(socket.isClosed, "the report only arrived because the connection closed")
            } finally {
                releaseDispatch.countDown()
                client.afterFeedTimerInstallAttempt = null
                close()
            }
        }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun aLateLineClosesTheExpiredWindowBeforeItCommits() =
        runBlocking {
            val scheduler = TestCoroutineScheduler()
            val timerDispatcher = StandardTestDispatcher(scheduler)
            val reports = Collections.synchronizedList(mutableListOf<FeedProfileSnapshot>())
            val dispatchEntered = CountDownLatch(1)
            val releaseDispatch = CountDownLatch(1)
            val timerStarted = CountDownLatch(1)
            val timerGate = CompletableDeferred<Unit>()
            val timerArms = AtomicInteger()
            val blockedLine = "a goblin blocks the dispatch"
            FeedProfiling.enabled = true
            FeedProfiling.reportInterval = 1.seconds
            FeedProfiling.onReport = { reports += it }
            val socket = IdleSocket()
            val (client, close) =
                startClient(
                    socket,
                    BlockingWindowRegistry(blockedLine, dispatchEntered, releaseDispatch),
                    // The publisher runs on the same virtual scheduler, so a report is delivered
                    // as soon as the test drains it.
                    feedPublisherDispatcher = timerDispatcher,
                    feedTimeSource = scheduler.timeSource,
                    feedTimerDispatcher = timerDispatcher,
                )
            try {
                // Hold the window's own timer, so only the read loop can close an expired window.
                client.beforeFeedTimerWait = {
                    timerStarted.countDown()
                    timerGate.await()
                }
                client.afterFeedTimerInstallAttempt = { timerArms.incrementAndGet() }
                client.connect("key")
                socket.send("<mode id=\"GAME\"/>")
                withTimeout(5.seconds) {
                    while (timerArms.get() < 1) {
                        scheduler.runCurrent()
                        delay(5.milliseconds)
                    }
                }
                scheduler.runCurrent()
                assertTrue(timerStarted.await(10, TimeUnit.SECONDS), "the window timer never reached its wait")
                // This line parses early in the window, then its dispatch spans the cutoff.
                socket.send(blockedLine)
                assertTrue(dispatchEntered.await(10, TimeUnit.SECONDS), "the read loop never reached the blocked dispatch")
                // Cross the cutoff while the timer stays parked and the line stays in dispatch.
                scheduler.advanceTimeBy(FeedProfiling.reportInterval.inWholeMilliseconds + 100)
                scheduler.runCurrent()
                assertTrue(reports.isEmpty(), "a parked timer or the held dispatch published early: $reports")
                // Let the late line commit. The read loop must close window 1 before recording it,
                // or the late sample would be charged to the expired window.
                releaseDispatch.countDown()
                withTimeout(5.seconds) {
                    while (reports.isEmpty()) {
                        scheduler.runCurrent()
                        delay(5.milliseconds)
                    }
                }
                val first = reports.single()
                assertEquals(1, first.lines, "the late line was counted in the expired window")
                // Window 1 ends at the cutoff window 2 starts from, so the 100ms between the cutoff
                // and the late commit is counted in neither summary.
                assertEquals(
                    FeedProfiling.reportInterval.inWholeMilliseconds,
                    first.windowMs,
                    "window 1's duration must end at window 2's start: ${first.windowMs}ms",
                )
                withTimeout(5.seconds) {
                    while (timerArms.get() < 2) {
                        scheduler.runCurrent()
                        delay(5.milliseconds)
                    }
                }
                scheduler.runCurrent()
                // The read loop retired the held timer when it armed window 2; releasing it must
                // not publish the expired window a second time.
                timerGate.complete(Unit)
                scheduler.runCurrent()
                assertEquals(1, reports.size, "the retired timer published: $reports")
                // Window 2 opened at window 1's cutoff, so it is due one interval after that.
                val secondCutoff = FeedProfiling.reportInterval.inWholeMilliseconds * 2
                scheduler.advanceTimeBy(secondCutoff - 1 - scheduler.currentTime)
                scheduler.runCurrent()
                assertEquals(1, reports.size, "window 2 published before its deadline")
                scheduler.advanceTimeBy(1)
                scheduler.runCurrent()
                withTimeout(5.seconds) {
                    while (reports.size < 2) {
                        scheduler.runCurrent()
                        delay(5.milliseconds)
                    }
                }
                val second = reports[1]
                assertEquals(1, second.lines, "the late line must open the next window")
                assertEquals(
                    FeedProfiling.reportInterval.inWholeMilliseconds,
                    second.windowMs,
                    "window 2 did not cover exactly the interval after the first cutoff: ${second.windowMs}ms",
                )
                assertFalse(socket.isClosed, "the report only arrived because the connection closed")
            } finally {
                releaseDispatch.countDown()
                timerGate.complete(Unit)
                client.beforeFeedTimerWait = null
                client.afterFeedTimerInstallAttempt = null
                close()
            }
        }

    private suspend fun runClient(
        lines: List<String>,
        registry: WindowRegistry = RecordingWindowRegistry(),
        afterDisconnect: suspend () -> Unit = {},
    ) {
        val (client, close) = startClient(ScriptedSocket(lines), registry)
        val stallsDrained = CountDownLatch(1)
        client.afterFeedStallPublisherFinished = { stallsDrained.countDown() }
        try {
            client.connect("key")
            withTimeout(10.seconds) { client.disconnected.first { it } }
            // Publishing runs off the read loop; the caller can wait for it before this scope closes.
            afterDisconnect()
            // EOF leaves queued stalls to drain; wait for them before close() retires the publisher.
            if (client.feedStallPublisherStarted) {
                assertTrue(stallsDrained.await(10, TimeUnit.SECONDS), "the stall publisher never drained")
            }
        } finally {
            client.afterFeedStallPublisherFinished = null
            close()
        }
    }

    /** Starts a client over [socket], returning the teardown that also releases its log handle. */
    private suspend fun startClient(
        socket: WarlockSocket,
        registry: WindowRegistry = RecordingWindowRegistry(),
        ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
        feedPublisherDispatcher: CoroutineDispatcher = Dispatchers.IO,
        feedTimeSource: TimeSource = TimeSource.Monotonic,
        feedTimerDispatcher: CoroutineDispatcher = Dispatchers.Default,
    ): Pair<WraythClient, suspend () -> Unit> {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val tempDir = Files.createTempDirectory("wrayth-feed").toString()
        val configStore = ClientConfigStore(tempDir, SystemFileSystem)
        configStore.mutateClient { it.copy(logType = "NONE") }
        val dirs = WarlockDirs(homeDir = tempDir, dataDir = tempDir, configDir = tempDir, logDir = tempDir)
        val settings = ClientSettingRepository(InMemoryClientSettingDao(), configStore, dirs, SettingsProblems(tempDir))
        val logging = LoggingRepository(settings, scope)
        val client =
            WraythClient(
                characterRepository = CharacterRepository(configStore),
                windowRegistry = registry,
                fileLogging = logging,
                ioDispatcher = ioDispatcher,
                socket = socket,
                commandListStore = null,
                feedPublisherDispatcher = feedPublisherDispatcher,
                feedTimeSource = feedTimeSource,
                feedTimerDispatcher = feedTimerDispatcher,
            )
        return client to {
            // Windows' NTFS keeps the log handle open until it is closed explicitly.
            try {
                client.close()
            } finally {
                logging.close()
                scope.cancel()
            }
        }
    }
}

/** Blocks [blockedText]'s append to main while dispatch runs, so a test can toggle profiling mid-dispatch. */
private class BlockingWindowRegistry(
    private val blockedText: String,
    private val entered: CountDownLatch,
    private val release: CountDownLatch,
) : WindowRegistry by RecordingWindowRegistry() {
    private val blocked = AtomicBoolean(false)

    override fun getOrCreateStream(name: String): TextStream =
        object : TextStream by RecordingStream(name) {
            override suspend fun appendLine(
                text: StyledString,
                ignoreWhenBlank: Boolean,
                showWhenClosed: String?,
            ) {
                // The debug stream sees the raw line before parsing; only main's append is dispatch.
                if (name == "main" && text.toText().contains(blockedText) && blocked.compareAndSet(false, true)) {
                    entered.countDown()
                    release.await()
                }
            }
        }
}

/**
 * A single-worker dispatcher whose scheduled work a test can wait to finish. Without it, a publisher
 * launched separately from the read loop could still be queued when the assertion runs — and teardown
 * would cancel it before it set its flag, letting an eager publisher regression pass unnoticed.
 */
private class DrainableDispatcher : CoroutineDispatcher() {
    private val executor = Executors.newSingleThreadExecutor { runnable -> Thread(runnable, "feed-drain").apply { isDaemon = true } }
    private val queued = AtomicInteger()
    private val running = AtomicInteger()

    override fun dispatch(
        context: CoroutineContext,
        block: Runnable,
    ) {
        queued.incrementAndGet()
        executor.execute {
            running.incrementAndGet()
            queued.decrementAndGet()
            try {
                block.run()
            } finally {
                running.decrementAndGet()
            }
        }
    }

    /** Waits until the worker has run everything, including work scheduled while draining. */
    fun awaitIdle() {
        var idleSince = System.nanoTime()
        while (System.nanoTime() - idleSince < 100_000_000) {
            if (queued.get() == 0 && running.get() == 0) {
                Thread.sleep(2)
            } else {
                idleSince = System.nanoTime()
                Thread.sleep(2)
            }
        }
    }

    fun shutdown() {
        executor.shutdownNow()
    }
}

/** Holds the connection open with nothing to read until a test [send]s a line. */
private class IdleSocket : WarlockSocket {
    private val incoming = Channel<String>(Channel.UNLIMITED)

    fun send(line: String) {
        incoming.trySend(line)
    }

    /** Reports the server's end of stream without closing the socket itself. */
    fun endInput() {
        incoming.close()
    }

    override var isClosed: Boolean = false
        private set

    /** Runs at the top of the first [close], so a test can observe state before the transport is released. */
    var onClose: (() -> Unit)? = null

    /** Runs after the socket reports itself closed but before [close] returns, holding teardown open. */
    var closeGate: (() -> Unit)? = null

    /** Runs at input EOF before the read loop leaves it; blocks the loop without suspending. */
    var eofGate: (() -> Unit)? = null

    private val closed = AtomicBoolean(false)

    override suspend fun connect(
        host: String,
        port: Int,
    ) = Unit

    override suspend fun readLine(): String? {
        val line = incoming.receiveCatching().getOrNull()
        if (line == null) eofGate?.invoke()
        return line
    }

    override suspend fun readAvailable(min: Int): String? = readLine()?.let { it + "\n" }

    override fun ready(): Boolean = !incoming.isEmpty

    override suspend fun write(text: String) = Unit

    override fun close() {
        // Like NetworkSocket: the first close reports itself closed and then tears down; a later one
        // returns at once, so a read loop racing it cannot wait on teardown it does not own.
        if (!closed.compareAndSet(false, true)) return
        onClose?.invoke()
        isClosed = true
        // Unblock a read loop waiting for the next line, as a real closed socket would.
        incoming.close()
        closeGate?.invoke()
    }
}
