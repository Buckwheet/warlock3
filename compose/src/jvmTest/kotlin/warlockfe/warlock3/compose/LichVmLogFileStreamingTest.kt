package warlockfe.warlock3.compose

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withTimeout
import warlockfe.warlock3.compose.lichvm.fixtures.AgentEvent
import warlockfe.warlock3.compose.lichvm.fixtures.AgentScript
import warlockfe.warlock3.compose.lichvm.fixtures.FakeLichVmAgent
import warlockfe.warlock3.compose.lichvm.fixtures.withFakeLichVmAgent
import warlockfe.warlock3.core.lichvm.LichVmLogFileWriter
import warlockfe.warlock3.core.lichvm.LichVmUploads
import warlockfe.warlock3.core.lichvm.toLichVmLogFileSettings
import warlockfe.warlock3.core.prefs.LichVmSettings
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.SecureDirectoryStream
import java.util.Base64
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.time.Duration.Companion.seconds

@OptIn(ExperimentalCoroutinesApi::class)
class LichVmLogFileStreamingTest {
    private lateinit var root: Path

    @BeforeTest
    fun setUp() {
        root = Files.createTempDirectory("lichvm-log-file-streaming-test")
    }

    @AfterTest
    fun tearDown() {
        deleteTestDir(root)
    }

    private fun supportsSecureDirectoryStreams(): Boolean = Files.newDirectoryStream(root).use { it is SecureDirectoryStream<*> }

    @Test
    fun logFileFramesAreWrittenToConfiguredLocalLogsDirectory() =
        runBlocking {
            if (!supportsSecureDirectoryStreams()) return@runBlocking
            withTimeout(20.seconds) {
                val logsDir = root.resolve("local-logs")
                val httpClient = newLichVmHttpClient(Dispatchers.IO)
                val container =
                    testAppContainer(
                        dir = Files.createDirectories(root.resolve("app")),
                        ioDispatcher = Dispatchers.IO,
                        lichVmClientFactory = { httpClient },
                        lichVmLogFileHandler = LichVmLogFileWriter(Dispatchers.IO),
                    )
                val relative = "GS3-TestCharacter/2026/12/2026-12-22_06-15-00.xml"
                val first = "<log>first</log>".encodeToByteArray()
                val second = "<log>second</log>".encodeToByteArray()
                val script =
                    AgentScript(
                        runningEvents =
                            listOf(
                                AgentEvent.LogFile(path = relative, dataB64 = encode(first)),
                                // A rejected chunk must not break the connection or later chunks.
                                AgentEvent.LogFile(path = "../evil.xml", dataB64 = encode("nope".encodeToByteArray())),
                                AgentEvent.LogFile(path = relative, dataB64 = encode(second)),
                            ),
                    )
                try {
                    container.clientSettings.saveLichVmSettings(
                        LichVmSettings(
                            baseUrl = "https://lich.example.test",
                            controlToken = "control-token",
                            lichLogsDir = logsDir.toString(),
                        ),
                    )
                    val settings = container.clientSettings.getLichVmSettings()
                    val agent = container.createLichVmSocketAgent()
                    agent.configureLogFiles(settings.toLichVmLogFileSettings(), container.lichVmLogFileHandler)
                    withFakeLichVmAgent(script) { fake ->
                        agent.connect(
                            LichVmSession(
                                id = "session-1",
                                websocketUrl = fake.url,
                                token = FakeLichVmAgent.DEFAULT_TOKEN,
                            ),
                        )
                        agent.start(
                            LichVmCharacter(
                                name = "TestCharacter",
                                gameCode = "GS3",
                                frontend = "stormfront",
                                sal = listOf("GAME=GS3", "KEY=test-key"),
                            ),
                            LichVmUploads(),
                        )
                        agent.awaitStarted()

                        val target = logsDir.resolve(relative)
                        awaitFileBytes(target, first + second)
                        assertContentEquals(first + second, Files.readAllBytes(target))
                        assertFalse(Files.exists(root.resolve("evil.xml")))
                        assertFalse(Files.exists(logsDir.resolve("evil.xml")))
                        agent.close()
                    }
                } finally {
                    httpClient.close()
                    container.close()
                }
            }
        }

    @Test
    fun savedPickerSelectionReceivesChunkAfterAppReopens() =
        runBlocking {
            if (!supportsSecureDirectoryStreams()) return@runBlocking
            withTimeout(30.seconds) {
                val appDir = Files.createDirectories(root.resolve("reopen-app"))
                val logsDir = Files.createDirectories(root.resolve("picked-logs"))
                val relative = "GS3-Picker/2026/12/2026-12-22_06-15-00.log"
                val content = "saved picker selection".encodeToByteArray()
                Dispatchers.setMain(Dispatchers.Default)
                try {
                    val firstClient = newLichVmHttpClient(Dispatchers.IO)
                    val first =
                        testAppContainer(
                            dir = appDir,
                            ioDispatcher = Dispatchers.IO,
                            lichVmClientFactory = { firstClient },
                            lichVmLogFileHandler = LichVmLogFileWriter(Dispatchers.IO),
                        )
                    val viewModel = first.settingsViewModelFactory.general(initialCharacter = null)
                    // This is the setter the picker callback invokes with the chosen directory.
                    viewModel.updateLichVmLogsDirectory(logsDir.toString())
                    viewModel.saveLichVmSettings()
                    withTimeout(10.seconds) {
                        while (!viewModel.lichVmSaved && viewModel.lichVmError == null) {
                            delay(10)
                        }
                    }
                    assertNull(viewModel.lichVmError)
                    first.close()

                    val reopenedClient = newLichVmHttpClient(Dispatchers.IO)
                    val reopened =
                        testAppContainer(
                            dir = appDir,
                            ioDispatcher = Dispatchers.IO,
                            lichVmClientFactory = { reopenedClient },
                            lichVmLogFileHandler = LichVmLogFileWriter(Dispatchers.IO),
                        )
                    try {
                        val settings = reopened.clientSettings.getLichVmSettings()
                        assertEquals(logsDir.toString(), settings.lichLogsDir)
                        val agent = reopened.createLichVmSocketAgent()
                        agent.configureLogFiles(settings.toLichVmLogFileSettings(), reopened.lichVmLogFileHandler)
                        val script =
                            AgentScript(
                                runningEvents =
                                    listOf(
                                        AgentEvent.LogFile(path = relative, dataB64 = encode(content)),
                                    ),
                            )
                        withFakeLichVmAgent(script) { fake ->
                            agent.connect(
                                LichVmSession(
                                    id = "session-reopen",
                                    websocketUrl = fake.url,
                                    token = FakeLichVmAgent.DEFAULT_TOKEN,
                                ),
                            )
                            agent.start(
                                LichVmCharacter(
                                    name = "Picker",
                                    gameCode = "GS3",
                                    frontend = "stormfront",
                                    sal = listOf("GAME=GS3", "KEY=test-key"),
                                ),
                                LichVmUploads(),
                            )
                            agent.awaitStarted()

                            val target = logsDir.resolve(relative)
                            awaitFileBytes(target, content)
                            assertContentEquals(content, Files.readAllBytes(target))
                            agent.close()
                        }
                    } finally {
                        reopened.close()
                        reopenedClient.close()
                    }
                } finally {
                    Dispatchers.resetMain()
                }
            }
        }

    private suspend fun awaitFileBytes(
        path: Path,
        expected: ByteArray,
    ) {
        while (true) {
            if (Files.exists(path) && Files.readAllBytes(path).contentEquals(expected)) return
            delay(10)
        }
    }

    private fun encode(bytes: ByteArray): String = Base64.getEncoder().encodeToString(bytes)
}
