package warlockfe.warlock3.compose

import io.ktor.client.HttpClient
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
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
import java.util.Base64
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertFalse
import kotlin.time.Duration.Companion.seconds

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

    @Test
    fun logFileFramesAreWrittenToConfiguredLocalLogsDirectory() =
        runBlocking {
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
