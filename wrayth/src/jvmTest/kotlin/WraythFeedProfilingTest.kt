import co.touchlab.kermit.LogWriter
import co.touchlab.kermit.Logger
import co.touchlab.kermit.Severity
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.io.files.SystemFileSystem
import warlockfe.warlock3.core.client.WarlockSocket
import warlockfe.warlock3.core.prefs.SettingsProblems
import warlockfe.warlock3.core.prefs.config.ClientConfigStore
import warlockfe.warlock3.core.prefs.repositories.CharacterRepository
import warlockfe.warlock3.core.prefs.repositories.ClientSettingRepository
import warlockfe.warlock3.core.prefs.repositories.LoggingRepository
import warlockfe.warlock3.core.text.StyledString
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
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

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

            runClient(lines)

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
    fun aRestartDuringADispatchKeepsOnlyFreshWork() =
        runBlocking {
            val reports = Collections.synchronizedList(mutableListOf<FeedProfileSnapshot>())
            val stalls = Collections.synchronizedList(mutableListOf<FeedStallEvent>())
            FeedProfiling.enabled = true
            FeedProfiling.reportInterval = Duration.ZERO
            // Everything is a stall, so a dispatch finishing after the restart would be visible.
            FeedProfiling.stallThreshold = Duration.ZERO
            FeedProfiling.onReport = { reports += it }
            FeedProfiling.onStall = { stalls += it }
            val blockedLine = "a goblin arrives in the blocked line"
            val freshLine = "ok"
            val entered = CountDownLatch(1)
            val release = CountDownLatch(1)
            val run =
                thread {
                    runBlocking {
                        runClient(
                            listOf("<mode id=\"GAME\"/>", blockedLine, freshLine),
                            BlockingWindowRegistry(blockedLine, entered, release),
                        )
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

            // Only the fresh line's window may report; the blocked line finished under no window.
            assertFalse(reports.any { it.chars == blockedLine.length.toLong() }, "a stale line fed a report: $reports")
            assertTrue(reports.any { it.chars == freshLine.length.toLong() }, "the fresh line never reported: $reports")
            assertFalse(
                stalls.any { it.stage == "dispatch" && it.detail.startsWith("chars=${blockedLine.length} ") },
                "a dispatch finishing after Stop published a stall: $stalls",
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
                            logging.countDown()
                            release.await()
                        }
                    }
                },
            )
            val run =
                thread {
                    runBlocking { runClient(listOf("<mode id=\"GAME\"/>", "a goblin arrives")) }
                }
            try {
                assertTrue(logging.await(10, TimeUnit.SECONDS), "the report never reached the log writer")
                // Stop and restart while the old run's payload is waiting to publish.
                FeedProfiling.enabled = false
                FeedProfiling.enabled = true
                val freshRunId = FeedProfiling.currentRunId()
                release.countDown()
                run.join(10_000)

                assertFalse(reports.any { it.runId == oldRunId }, "the replaced run's report was published: $reports")
                assertTrue(reports.any { it.runId == freshRunId }, "the fresh run never reported: $reports")
            } finally {
                release.countDown()
                Logger.setLogWriters(savedWriters)
                run.join(5_000)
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

            runClient(listOf("<mode id=\"GAME\"/>", "a goblin arrives"))

            assertEquals(0, reports.get(), "a disabled feed reported")
            assertEquals(0, stalls.get(), "a disabled feed reported a stall")
        }

    @Test
    fun anIdleConnectionPublishesItsCompletedWindow() =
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
            val socket = IdleSocket(listOf("<mode id=\"GAME\"/>", "a goblin arrives"))
            val (client, close) = startClient(socket)
            try {
                client.connect("key")
                // The read loop is blocked on an open socket with nothing more to read.
                assertTrue(reported.await(10, TimeUnit.SECONDS), "the idle connection never published its window")
                assertFalse(socket.isClosed, "the report only arrived because the connection closed")
                assertEquals(2, reports.sumOf { it.lines }, "the completed window was not published")
            } finally {
                close()
            }
        }

    private suspend fun runClient(
        lines: List<String>,
        registry: WindowRegistry = RecordingWindowRegistry(),
    ) {
        val (client, close) = startClient(ScriptedSocket(lines), registry)
        try {
            client.connect("key")
            withTimeout(10.seconds) { client.disconnected.first { it } }
        } finally {
            close()
        }
    }

    /** Starts a client over [socket], returning the teardown that also releases its log handle. */
    private suspend fun startClient(
        socket: WarlockSocket,
        registry: WindowRegistry = RecordingWindowRegistry(),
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
                ioDispatcher = Dispatchers.IO,
                socket = socket,
                commandListStore = null,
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

/** Serves [lines] and then holds the connection open, so the read loop waits with nothing to read. */
private class IdleSocket(
    lines: List<String>,
) : WarlockSocket {
    private val incoming = Channel<String>(Channel.UNLIMITED)

    init {
        lines.forEach { incoming.trySend(it) }
    }

    override var isClosed: Boolean = false
        private set

    override suspend fun connect(
        host: String,
        port: Int,
    ) = Unit

    override suspend fun readLine(): String? = incoming.receiveCatching().getOrNull()

    override suspend fun readAvailable(min: Int): String? = readLine()?.let { it + "\n" }

    override fun ready(): Boolean = !incoming.isEmpty

    override suspend fun write(text: String) = Unit

    override fun close() {
        isClosed = true
    }
}
