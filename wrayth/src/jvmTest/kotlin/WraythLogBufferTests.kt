import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeout
import kotlinx.io.files.SystemFileSystem
import warlockfe.warlock3.core.prefs.SettingsProblems
import warlockfe.warlock3.core.prefs.config.ClientConfigStore
import warlockfe.warlock3.core.prefs.repositories.CharacterRepository
import warlockfe.warlock3.core.prefs.repositories.ClientSettingRepository
import warlockfe.warlock3.core.prefs.repositories.LoggingRepository
import warlockfe.warlock3.core.util.FileLogger
import warlockfe.warlock3.core.util.LogType
import warlockfe.warlock3.core.util.WarlockDirs
import warlockfe.warlock3.wrayth.network.WraythClient
import java.io.File
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

// The pre-login lines wait in a bounded buffer, the character logger is shut by close(), and both
// happen even when an assertion fails half way through.
class WraythLogBufferTests {
    private val opened = mutableListOf<FileLogger>()
    private val clients = mutableListOf<WraythClient>()

    @Test
    fun bufferedLinesAreBoundedAndCloseRetiresThem() =
        runBlocking {
            val dir = Files.createTempDirectory("wrayth-log").toString()
            val scope = CoroutineScope(Dispatchers.IO)
            val app = "<app game='GS4' char='Tholan'/>"
            val nav = (1..WraythClient.MAX_LOG_BUFFER_SIZE).map { "<nav rm='$it'/>" }
            try {
                val client = newClient(dir, scope, listOf("<mode id='GAME'/>") + nav + app)
                client.awaitDisconnect()
                withTimeout(10.seconds) { while (logFile(dir).lastOrNull() != app) delay(10) }
                assertTrue(logFile(dir).let { it.size == WraythClient.MAX_LOG_BUFFER_SIZE && it.first() == "<nav rm='2'/>" })
                client.close()
                // The cleanup holds logMutex across the writer close, so this waits it out.
                awaitClosed(client)
                opened.single().write("<nav rm='dropped'/>", false, LogType.COMPLETE)
                delay(100)
                assertTrue(logFile(dir).none { it.contains("dropped") })
                // A session closed before <app> names a character drops only the pending lines.
                val pending = newClient(dir, scope, listOf("<nav rm='1'/>"))
                pending.awaitDisconnect()
                assertTrue((value(pending, "logBuffer") as ArrayDeque<*>).isNotEmpty())
                pending.close()
                awaitClosed(pending)
                assertTrue((value(pending, "logBuffer") as ArrayDeque<*>).isEmpty())
            } finally {
                clients.forEach { it.close() }
                scope.cancel()
                opened.forEach { it.close() }
                File(dir).deleteRecursively()
            }
        }

    private suspend fun WraythClient.awaitDisconnect() = withTimeout(10.seconds) { disconnected.first { it } }

    private suspend fun awaitClosed(client: WraythClient) =
        withTimeout(10.seconds) {
            val mutex = value(client, "logMutex") as Mutex
            while (!mutex.withLock { value(client, "logClosed") as Boolean }) delay(1)
        }

    private fun value(
        client: WraythClient,
        name: String,
    ): Any? =
        WraythClient::class.java
            .getDeclaredField(name)
            .apply { isAccessible = true }
            .get(client)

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
