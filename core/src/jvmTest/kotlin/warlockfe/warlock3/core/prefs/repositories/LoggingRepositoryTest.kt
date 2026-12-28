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
import warlockfe.warlock3.core.util.PlatformBufferedWriter
import warlockfe.warlock3.core.util.WarlockDirs
import java.io.File
import java.io.IOException
import java.nio.file.Files
import kotlin.coroutines.CoroutineContext
import kotlin.io.path.deleteRecursively
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource

/**
 * The settings a [LoggingRepository] logs under are shared into a StateFlow on a scope of the
 * caller's choosing, and a game line can arrive before that sharing coroutine has had a chance to
 * run. These cover the two ways that used to leave the repository with no settings at all, each of
 * which turned the next logged line into a crash ("Attempted to print log before settings were
 * loaded") that took the client down mid-session.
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
        var repository: LoggingRepository? = null
        try {
            repository = LoggingRepository(newClientSettings(), scope)
            runBlocking { repository.logSimple("gs4_tholan") { "You are stunned." } }
            assertLogged("gs4_tholan", "You are stunned.")
        } finally {
            runBlocking { repository?.close() }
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
        var repository: LoggingRepository? = null
        try {
            repository = LoggingRepository(newClientSettings(), scope)
            assertTrue(failures.isEmpty(), "sharing coroutine failed: ${failures.firstOrNull()}")
            runBlocking { repository.logSimple("gs4_tholan") { "You are stunned." } }
            assertLogged("gs4_tholan", "You are stunned.")
        } finally {
            runBlocking { repository?.close() }
            scope.cancel()
        }
    }

    @Test
    fun closingLoggersClosesTheirWritersAndKeepsTheSharedDispatcherRunning() {
        val opened = mutableListOf<FileLogger>()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        try {
            val repository =
                LoggingRepository(newClientSettings(), scope) { path ->
                    FileLogger.getLogger(path)?.also { opened += it }
                }
            runBlocking {
                repository.logSimple("tholan") { "stunned" }
                repository.logSimple("other") { "another" }
                repository.closeLogger("tholan")
                assertWriterClosed(opened[0])
                repository.logSimple("other") { "still open" }
                repository.logSimple("tholan") { "recovered" }
                assertTrue(opened.size == 3, "closeLogger only closed tholan")
                repository.close()
                listOf(opened[1], opened[2]).forEach(::assertWriterClosed)
                repository.logSimple("tholan") { "after close" }
                repository.logSimple("other") { "another line" }
                assertTrue(opened.size == 5, "closed loggers are replaced")
                repository.close()
                listOf("stunned", "recovered", "after close").forEach { assertLogged("tholan", it) }
                listOf("another", "still open", "another line").forEach { assertLogged("other", it) }
            }
        } finally {
            scope.cancel()
            runBlocking { opened.forEach { runCatching { it.close() } } }
        }
    }

    @Test
    fun disabledLoggingDoesNotDispatchToTheBlockingPool() =
        runBlocking {
            val settings = newClientSettings()
            settings.putLoggingType(LogType.NONE)
            var dispatches = 0
            val dispatcher =
                object : CoroutineDispatcher() {
                    override fun dispatch(
                        context: CoroutineContext,
                        block: Runnable,
                    ) {
                        dispatches++
                    }
                }
            val scope = CoroutineScope(SupervisorJob() + NeverDispatched)
            try {
                val repository = LoggingRepository(settings, scope, dispatcher)
                repository.logSimple("tholan") { error("a disabled log must not build its message") }
                assertEquals(0, dispatches)
            } finally {
                scope.cancel()
            }
        }

    private fun assertWriterClosed(logger: FileLogger) {
        val field = FileLogger::class.java.getDeclaredField("writer")
        field.isAccessible = true
        val writer = field.get(logger) as PlatformBufferedWriter
        assertFailsWith<IOException> { writer.writer!!.write("closed") }
    }

    @Test
    fun openLoggerCountIsZeroBeforeAnyLoggingAndOneAfterOneLoggedLine() {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        try {
            val repository =
                LoggingRepository(newClientSettings(), scope) { path ->
                    FileLogger.getLogger(path)
                }
            assertEquals(0, repository.openLoggerCount)
            runBlocking { repository.logSimple("tholan") { "stunned" } }
            assertEquals(1, repository.openLoggerCount)
            runBlocking { repository.close() }
        } finally {
            scope.cancel()
        }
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
        assertTrue(awaitLoggedLine(name)?.lines()?.any { it.endsWith(message) } == true, "expected a line ending in \"$message\"")
    }

    /** [FileLogger] writes on a thread of its own, so the line lands a moment after logging it. */
    private fun awaitLoggedLine(name: String): String? {
        val deadline = TimeSource.Monotonic.markNow() + 10.seconds
        while (true) {
            val line =
                File(logDir, name)
                    .listFiles()
                    ?.joinToString("\n") { it.readText() }
                    ?.trim()
            if (!line.isNullOrEmpty()) return line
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
