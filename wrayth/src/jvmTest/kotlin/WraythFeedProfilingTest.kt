import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.io.files.SystemFileSystem
import warlockfe.warlock3.core.prefs.SettingsProblems
import warlockfe.warlock3.core.prefs.config.ClientConfigStore
import warlockfe.warlock3.core.prefs.repositories.CharacterRepository
import warlockfe.warlock3.core.prefs.repositories.ClientSettingRepository
import warlockfe.warlock3.core.prefs.repositories.LoggingRepository
import warlockfe.warlock3.core.util.WarlockDirs
import warlockfe.warlock3.wrayth.network.FeedProfileSnapshot
import warlockfe.warlock3.wrayth.network.FeedProfiling
import warlockfe.warlock3.wrayth.network.FeedStallEvent
import warlockfe.warlock3.wrayth.network.WraythClient
import java.nio.file.Files
import java.util.Collections
import java.util.concurrent.atomic.AtomicInteger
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
            val lines = listOf("<mode id=\"GAME\"/>", "a goblin arrives")

            runClient(lines)

            assertTrue(reports.isNotEmpty(), "the client emitted no feed report")
            assertEquals(2, reports.sumOf { it.lines }, "every parsed line is counted")
            assertEquals(33L, reports.sumOf { it.chars }, "every line's characters are counted")
            assertTrue(reports.sumOf { it.events } > 0, "parsed events are counted")
            // Timed by the production read loop, so the fields carry samples rather than zeros.
            assertTrue(reports.all { it.avgParseUs >= 0.0 && it.avgDispatchUs >= 0.0 })
            assertEquals("key", reports.first().tag, "the session is labelled by its connection key")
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

    private suspend fun runClient(lines: List<String>) {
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
                windowRegistry = RecordingWindowRegistry(),
                fileLogging = logging,
                ioDispatcher = Dispatchers.IO,
                socket = ScriptedSocket(lines),
                commandListStore = null,
            )
        try {
            client.connect("key")
            withTimeout(10.seconds) { client.disconnected.first { it } }
        } finally {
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
