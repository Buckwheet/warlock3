import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.io.files.SystemFileSystem
import warlockfe.warlock3.core.prefs.SettingsProblems
import warlockfe.warlock3.core.prefs.config.ClientConfigStore
import warlockfe.warlock3.core.prefs.repositories.CharacterRepository
import warlockfe.warlock3.core.prefs.repositories.ClientSettingRepository
import warlockfe.warlock3.core.prefs.repositories.LoggingRepository
import warlockfe.warlock3.core.util.FileLogger
import warlockfe.warlock3.core.util.PlatformBufferedWriter
import warlockfe.warlock3.core.util.WarlockDirs
import warlockfe.warlock3.wrayth.network.WraythClient
import java.io.File
import java.io.IOException
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

class WraythLogBufferTests {
    private val opened = mutableListOf<FileLogger>()
    private val clients = mutableListOf<WraythClient>()

    @Test
    fun bufferedLinesAreBoundedAndCloseRetiresThem() =
        runBlocking {
            val dir = Files.createTempDirectory("wrayth-log").toString()
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined) // starts in place
            val app = "<app game='GS4' char='Tholan'/>"
            val nav = (1..WraythClient.MAX_LOG_BUFFER_SIZE).map { "<nav rm='$it'/>" }
            try {
                val client = newClient(dir, scope, listOf("<mode id='GAME'/>") + nav + app)
                client.awaitDisconnect()
                withTimeout(10.seconds) { while (logFile(dir).lastOrNull() != app) delay(10) }
                val logged = logFile(dir)
                assertTrue(logged.size == WraythClient.MAX_LOG_BUFFER_SIZE && logged.first() == "<nav rm='2'/>")
                val writer = opened.single() // the client's own logger, captured before close forgets it
                client.close()
                // The cleanup holds logMutex across the writer close, so this waits it out.
                awaitClosed(client)
                assertEquals(0, logState(client).second)
                awaitWriterClosed(writer)
                // A session closed before <app> names a character drops only the pending lines.
                val pending = newClient(dir, scope, listOf("<nav rm='1'/>"))
                pending.awaitDisconnect()
                assertTrue(logState(pending).second > 0)
                pending.close()
                awaitClosed(pending)
                assertEquals(0, logState(pending).second)
            } finally {
                clients.forEach { it.close() }
                scope.cancel()
                withTimeoutOrNull(10.seconds) { clients.forEach { awaitClosed(it) } }
                opened.toList().forEach { it.close() }
                File(dir).deleteRecursively()
            }
        }

    private suspend fun WraythClient.awaitDisconnect() = withTimeout(10.seconds) { disconnected.first { it } }

    private suspend fun awaitClosed(client: WraythClient) = withTimeout(10.seconds) { while (!logState(client).first) delay(1) }

    private suspend fun logState(client: WraythClient): Pair<Boolean, Int> =
        (value(client, "logMutex") as Mutex).withLock {
            (value(client, "logClosed") as Boolean) to (value(client, "logBuffer") as ArrayDeque<*>).size
        }

    private fun value(
        client: WraythClient,
        name: String,
    ): Any? =
        WraythClient::class.java
            .getDeclaredField(name)
            .apply { isAccessible = true }
            .get(client)

    // The close task is queued on logWorker after logClosed flips, so wait for the writer itself to
    // close instead of sampling it at the moment logClosed becomes visible.
    private suspend fun awaitWriterClosed(logger: FileLogger) {
        val field = FileLogger::class.java.getDeclaredField("writer").apply { isAccessible = true }
        val writer = (field.get(logger) as PlatformBufferedWriter).writer!!
        withTimeout(10.seconds) {
            while (true) {
                val closed =
                    try {
                        writer.write("closed")
                        false
                    } catch (_: IOException) {
                        true
                    }
                if (closed) break
                delay(1)
            }
        }
    }

    private suspend fun newClient(
        dir: String,
        scope: CoroutineScope,
        lines: List<String>,
    ): WraythClient {
        val store = ClientConfigStore(dir, SystemFileSystem)
        store.mutateClient { it.copy(logType = "COMPLETE", logTimestamps = false) }
        val settings = ClientSettingRepository(InMemoryClientSettingDao(), store, WarlockDirs(dir, dir, dir, dir), SettingsProblems(dir))
        val logging = LoggingRepository(settings, scope) { path -> FileLogger.getLogger(path)?.also { opened += it } }
        val client =
            WraythClient(CharacterRepository(store), RecordingWindowRegistry(), logging, Dispatchers.IO, ScriptedSocket(lines), null)
        clients += client
        client.connect("key")
        return client
    }

    private fun logFile(dir: String): List<String> = File(dir, "GS4_Tholan").listFiles().orEmpty().flatMap { it.readLines() }
}
