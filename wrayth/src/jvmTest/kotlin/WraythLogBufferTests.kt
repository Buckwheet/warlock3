import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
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
import warlockfe.warlock3.wrayth.network.WraythClient
import java.io.File
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

class WraythLogBufferTests {
    private lateinit var logging: LoggingRepository
    private val loggers = LoggingRepository::class.java.getDeclaredField("loggers").apply { isAccessible = true }

    @Test
    fun bufferedLinesAreBoundedAndCloseRetiresThem() =
        runBlocking {
            val dir = Files.createTempDirectory("wrayth-log").toString()
            val app = "<app game='GS4' char='Tholan'/>"
            val client = newClient(dir, listOf("<mode id='GAME'/>") + (1..WraythClient.MAX_LOG_BUFFER_SIZE).map { "<nav rm='$it'/>" } + app)
            withTimeout(10.seconds) { client.disconnected.first { it } }
            var logged: List<String> = emptyList()
            withTimeout(10.seconds) { while (logged.lastOrNull() != app) logged = logFile(dir).also { delay(10) } }
            assertTrue(logged.size == WraythClient.MAX_LOG_BUFFER_SIZE && logged.first() == "<nav rm='2'/>")
            assertEquals(1, (loggers.get(logging) as Map<*, *>).size)
            client.close()
            withTimeout(10.seconds) { while ((loggers.get(logging) as Map<*, *>).isNotEmpty()) delay(10) }
            // A client closed before <app> names anyone drops what is still waiting.
            val pending = newClient(dir, listOf("<nav rm='1'/>"))
            withTimeout(10.seconds) { pending.disconnected.first { it } }
            val buffer = WraythClient::class.java.getDeclaredField("logBuffer").apply { isAccessible = true }
            assertTrue((buffer.get(pending) as ArrayDeque<*>).isNotEmpty())
            pending.close()
            withTimeout(10.seconds) { while ((buffer.get(pending) as ArrayDeque<*>).isNotEmpty()) delay(10) }
        }

    private suspend fun newClient(
        dir: String,
        lines: List<String>,
    ): WraythClient {
        val configStore = ClientConfigStore(dir, SystemFileSystem)
        configStore.mutateClient { it.copy(logType = "COMPLETE", logTimestamps = false) }
        val dirs = WarlockDirs(dir, dir, dir, dir)
        val settings = ClientSettingRepository(InMemoryClientSettingDao(), configStore, dirs, SettingsProblems(dir))
        logging = LoggingRepository(settings, CoroutineScope(Dispatchers.Unconfined))
        val characters = CharacterRepository(configStore)
        val registry = RecordingWindowRegistry()
        val socket = ScriptedSocket(lines)
        return WraythClient(characters, registry, logging, Dispatchers.IO, socket, null).also { it.connect("key") }
    }

    private fun logFile(dir: String): List<String> = File(dir, "GS4_Tholan").listFiles().orEmpty().flatMap { it.readLines() }
}
