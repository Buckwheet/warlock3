package warlockfe.warlock3.core.prefs.repositories

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import kotlinx.io.files.Path
import kotlinx.io.files.SystemFileSystem
import warlockfe.warlock3.core.prefs.SettingsProblems
import warlockfe.warlock3.core.prefs.config.ClientConfigStore
import warlockfe.warlock3.core.prefs.dao.ClientSettingDao
import warlockfe.warlock3.core.prefs.models.ClientSettingEntity
import warlockfe.warlock3.core.util.FileLogger
import warlockfe.warlock3.core.util.LogType
import warlockfe.warlock3.core.util.WarlockDirs
import java.io.File
import java.nio.file.Files
import kotlin.coroutines.CoroutineContext
import kotlin.io.path.deleteRecursively
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource

/**
 * The settings a [LoggingRepository] logs under are shared into a StateFlow on a scope of the
 * caller's choosing, and a game line can arrive before that sharing coroutine has had a chance to
 * run. These cover the two ways that used to leave the repository with no settings at all, each of
 * which turned the next logged line into a crash ("Attempted to print log before settings were
 * loaded") that took the client down mid-session.
 *
 * The owner of a logger can also close it, and loggers share one process-wide dispatcher, so
 * closing one logger must not stop the others -- or the ones opened later.
 */
class LoggingRepositoryTest {
    private lateinit var dir: Path
    private lateinit var configDir: String
    private lateinit var logDir: String

    @BeforeTest
    fun setUp() {
        dir = Path(Files.createTempDirectory("logging-test").toAbsolutePath().toString())
        configDir = Path(dir, "config").toString()
        logDir = Path(dir, "logs").toString()
    }

    @OptIn(kotlin.io.path.ExperimentalPathApi::class)
    @AfterTest
    fun tearDown() {
        java.nio.file.Path
            .of(dir.toString())
            .deleteRecursively()
    }

    /**
     * The sharing coroutine is dispatched rather than started in place, so on a busy dispatcher it
     * can sit queued behind other work while the game is already sending lines. [NeverDispatched] is
     * that delay taken to its limit: the coroutine never runs, and logging still has to work.
     */
    @Test
    fun logsBeforeTheSharingCoroutineHasRun() {
        val scope = CoroutineScope(SupervisorJob() + NeverDispatched)
        try {
            val repository = LoggingRepository(newClientSettings(), scope)
            runBlocking { repository.logSimple("gs4_tholan") { "You are stunned." } }
            assertLogged("gs4_tholan", "You are stunned.")
        } finally {
            scope.cancel()
        }
    }

    /**
     * Under an unconfined dispatcher the sharing coroutine starts inside the constructor, before the
     * rest of the object's properties are assigned. Its first act is to clear the map of open
     * loggers, so that map has to already exist; when it didn't, the coroutine died of a NPE and the
     * settings were never published at all.
     */
    @Test
    fun startingTheSharingCoroutineDuringConstructionDoesNotFail() {
        val failures = mutableListOf<Throwable>()
        val handler = CoroutineExceptionHandler { _, throwable -> failures.add(throwable) }
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined + handler)
        try {
            val repository = LoggingRepository(newClientSettings(), scope)
            assertTrue(failures.isEmpty(), "sharing coroutine failed: ${failures.firstOrNull()}")
            runBlocking { repository.logSimple("gs4_tholan") { "You are stunned." } }
            assertLogged("gs4_tholan", "You are stunned.")
        } finally {
            scope.cancel()
        }
    }

    /**
     * Closing a logger must let the next line open a fresh one for the same file, which then
     * appends to what the closed logger left behind.
     */
    @Test
    fun closeLoggerLetsTheNextLineOpenAFreshLogger() {
        // Unconfined: the sharing coroutine drains its one emission during construction, so it cannot
        // close the loggers these tests open later.
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        try {
            val repository = LoggingRepository(newClientSettings(), scope)
            runBlocking {
                repository.logSimple("gs4_tholan") { "You are stunned." }
                assertLogged("gs4_tholan", "You are stunned.")
                repository.closeLogger("gs4_tholan")
                repository.logSimple("gs4_tholan") { "You recover." }
                val lines = awaitLoggedLines("gs4_tholan", 2)
                assertTrue(
                    lines.size == 2 && lines[1].endsWith("You recover."),
                    "expected a reopened logger to append the second line, got $lines",
                )
                repository.close()
            }
        } finally {
            scope.cancel()
        }
    }

    /**
     * Shutdown closes every open logger, but the dispatcher they share outlives them: logging after
     * [LoggingRepository.close] still has to reach disk. A dispatcher closed along with a logger
     * would silently drop every line written afterwards.
     */
    @Test
    fun closeClosesEveryLoggerButKeepsTheSharedDispatcherRunning() {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        try {
            val repository = LoggingRepository(newClientSettings(), scope)
            runBlocking {
                repository.logSimple("gs4_tholan") { "You are stunned." }
                repository.logSimple("gs4_other") { "The other line." }
                assertTrue(awaitLoggedLines("gs4_tholan", 1).size == 1)
                assertTrue(awaitLoggedLines("gs4_other", 1).size == 1)

                // close() joins each logger, so what they had queued is already on disk when it returns.
                repository.close()
                assertEquals(
                    listOf("You are stunned."),
                    loggedLines("gs4_tholan").map { it.substringAfter("] ") },
                )
                assertEquals(
                    listOf("The other line."),
                    loggedLines("gs4_other").map { it.substringAfter("] ") },
                )
                repository.close()

                repository.logSimple("gs4_tholan") { "You recover." }
                repository.logSimple("gs4_other") { "Another line." }
                assertTrue(
                    awaitLoggedLines("gs4_tholan", 2).size == 2,
                    "expected logging to resume after close()",
                )
                assertTrue(
                    awaitLoggedLines("gs4_other", 2).size == 2,
                    "expected logging to resume after close()",
                )
                repository.close()
            }
        } finally {
            scope.cancel()
        }
    }

    /**
     * [FileLogger.close] has to close the instance, not just drop it: a write after close must not
     * land in the file. The logger opened afterwards proves the shared dispatcher is still running.
     */
    @Test
    fun closingAFileLoggerDropsWritesAndTheSharedDispatcherSurvives() {
        val directory = Path(logDir, "direct")
        val logger = FileLogger.getLogger(directory)!!
        runBlocking {
            logger.write("first", addTimestamps = false, logType = LogType.SIMPLE)
            logger.close()
            // A closed logger drops the line instead of writing it.
            logger.write("dropped", addTimestamps = false, logType = LogType.SIMPLE)
        }

        val reopened = FileLogger.getLogger(directory)!!
        val lines =
            try {
                runBlocking { reopened.write("third", addTimestamps = false, logType = LogType.SIMPLE) }
                awaitLoggedLines(File(logDir, "direct"), 2)
            } finally {
                runBlocking { reopened.close() }
            }
        assertEquals(listOf("first", "third"), lines)
    }

    private fun newClientSettings(): ClientSettingRepository =
        ClientSettingRepository(
            clientSettingDao = LoggingTestClientSettingDao,
            clientConfigStore = ClientConfigStore(configDir, SystemFileSystem),
            warlockDirs =
                WarlockDirs(
                    homeDir = dir.toString(),
                    dataDir = dir.toString(),
                    configDir = configDir,
                    logDir = logDir,
                ),
            settingsProblems = SettingsProblems(configDir),
        )

    /** Log lines carry a leading timestamp by default, so only the tail of the line is compared. */
    private fun assertLogged(
        name: String,
        message: String,
    ) {
        val line = awaitLineEndingWith(File(logDir, name), message)
        assertTrue(line != null, "expected a line ending in \"$message\", got ${loggedLines(name)}")
    }

    private fun loggedLines(name: String): List<String> = readLoggedLines(File(logDir, name))

    private fun awaitLoggedLines(
        name: String,
        count: Int,
    ): List<String> = awaitLoggedLines(File(logDir, name), count)

    /**
     * Log files are named after the moment their logger was opened, so a logger reopened in another
     * second -- or another day -- writes a new file. Read all of them, in name order.
     */
    private fun readLoggedLines(directory: File): List<String> =
        directory
            .listFiles()
            ?.sortedBy { it.name }
            ?.flatMap { it.readLines() }
            ?.filter { it.isNotEmpty() }
            .orEmpty()

    private fun awaitLoggedLines(
        directory: File,
        count: Int,
    ): List<String> {
        val deadline = TimeSource.Monotonic.markNow() + 10.seconds
        while (true) {
            val lines = readLoggedLines(directory)
            if (lines.size >= count) return lines
            if (deadline.hasPassedNow()) return lines
            Thread.sleep(20)
        }
    }

    /** [FileLogger] queues its writes on the dispatcher shared by every logger, so a line lands a moment later. */
    private fun awaitLineEndingWith(
        directory: File,
        message: String,
    ): String? {
        val deadline = TimeSource.Monotonic.markNow() + 10.seconds
        while (true) {
            readLoggedLines(directory).firstOrNull { it.endsWith(message) }?.let { return it }
            if (deadline.hasPassedNow()) return null
            Thread.sleep(20)
        }
    }
}

/** Accepts work and never runs it, standing in for a dispatcher that hasn't gotten to it yet. */
private object NeverDispatched : CoroutineDispatcher() {
    override fun dispatch(
        context: CoroutineContext,
        block: Runnable,
    ) = Unit
}

private object LoggingTestClientSettingDao : ClientSettingDao {
    override suspend fun getAll(): List<ClientSettingEntity> = error("unused")

    override suspend fun getByKey(key: String): String? = error("unused")

    override fun observeByKey(key: String): Flow<String?> = flowOf(null)

    override suspend fun removeByKey(key: String) = error("unused")

    override suspend fun save(entity: ClientSettingEntity) = error("unused")
}
