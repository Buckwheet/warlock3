import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.onSubscription
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.io.files.SystemFileSystem
import warlockfe.warlock3.core.client.ClientEvent
import warlockfe.warlock3.core.client.ClientPromptEvent
import warlockfe.warlock3.core.prefs.SettingsProblems
import warlockfe.warlock3.core.prefs.config.ClientConfigStore
import warlockfe.warlock3.core.prefs.repositories.CharacterRepository
import warlockfe.warlock3.core.prefs.repositories.ClientSettingRepository
import warlockfe.warlock3.core.prefs.repositories.LoggingRepository
import warlockfe.warlock3.core.util.WarlockDirs
import warlockfe.warlock3.wrayth.network.WraythClient
import java.nio.file.Files
import java.util.Collections
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

// The explicit remote connection entry point used by transports that already authenticated and
// consumed the login transition (Lich MicroVM): no frontend handshake, XML parsing immediately.
class WraythClientRemoteTests {
    @Test
    fun remoteConnectionDoesNotSendFrontendHandshake() =
        runBlocking {
            val fixture = createFixture()
            try {
                fixture.client.connectRemote()
                withTimeout(AWAIT_TIMEOUT) { fixture.socket.readStarted.await() }
                assertTrue(fixture.socket.writes.isEmpty(), "remote startup wrote: ${fixture.socket.writes}")
            } finally {
                fixture.close()
            }
        }

    @Test
    fun remoteConnectionParsesXmlWithoutModeTag() =
        runBlocking {
            val fixture = createFixture()
            try {
                fixture.client.connectRemote()
                fixture.socket.receiveLine("""<prompt time="12345">&gt;</prompt>""")

                awaitCondition { fixture.hasEvent<ClientPromptEvent>() }

                assertFalse(
                    fixture.registry.lines("main").any { it.contains("<prompt") },
                    "the prompt was printed as raw text instead of being parsed",
                )
            } finally {
                fixture.close()
            }
        }

    @Test
    fun directConnectionStillSendsOriginalHandshake() =
        runBlocking {
            val fixture = createFixture()
            try {
                fixture.client.connect("test-game-key")
                withTimeout(AWAIT_TIMEOUT) { fixture.socket.readStarted.await() }

                assertEquals(2, fixture.socket.writes.size)
                assertEquals("test-game-key\n", fixture.socket.writes[0])
                assertTrue(
                    fixture.socket.writes[1].startsWith("/FE:WRAYTH"),
                    "unexpected frontend handshake: ${fixture.socket.writes[1]}",
                )
            } finally {
                fixture.close()
            }
        }

    @Test
    fun directConnectionStillWaitsForModeTag() =
        runBlocking {
            val fixture = createFixture()
            try {
                fixture.client.connect("test-game-key")
                fixture.socket.receiveLine("""<prompt time="12345">&gt;</prompt>""")

                // Raw mode prints the line verbatim rather than parsing the prompt tag.
                awaitCondition {
                    fixture.registry.lines("main").any { it.contains("<prompt") }
                }
                assertFalse(fixture.hasEvent<ClientPromptEvent>())

                fixture.socket.receiveLine("""<mode id="GAME"/>""")
                fixture.socket.receiveLine("""<prompt time="12346">&gt;</prompt>""")

                awaitCondition { fixture.hasEvent<ClientPromptEvent>() }
            } finally {
                fixture.close()
            }
        }

    @Test
    fun directCommandsRetainFrontendPrefix() =
        runBlocking {
            val fixture = createFixture()
            try {
                fixture.client.connect("test-game-key")
                withTimeout(AWAIT_TIMEOUT) { fixture.socket.readStarted.await() }

                fixture.client.sendCommandDirect("look")

                assertEquals("<c>look\n", fixture.socket.writes.last())
            } finally {
                fixture.close()
            }
        }

    private suspend fun createFixture(): ClientFixture {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val tempDir = Files.createTempDirectory("wrayth-remote").toString()
        val configStore = ClientConfigStore(tempDir, SystemFileSystem)
        configStore.mutateClient { it.copy(logType = "NONE") }
        val dirs = WarlockDirs(homeDir = tempDir, dataDir = tempDir, configDir = tempDir, logDir = tempDir)
        val settings = ClientSettingRepository(InMemoryClientSettingDao(), configStore, dirs, SettingsProblems(tempDir))
        val logging = LoggingRepository(settings, scope)
        val socket = ScriptedSocket(emptyList(), closeAfterLines = false)
        val registry = RecordingWindowRegistry()
        val client =
            WraythClient(
                characterRepository = CharacterRepository(configStore),
                windowRegistry = registry,
                fileLogging = logging,
                ioDispatcher = Dispatchers.IO,
                socket = socket,
                commandListStore = null,
            )
        val events = Collections.synchronizedList(mutableListOf<ClientEvent>())
        val subscribed = CompletableDeferred<Unit>()
        val collector =
            scope.launch(Dispatchers.Unconfined) {
                client.eventFlow.onSubscription { subscribed.complete(Unit) }.collect { events += it }
            }
        subscribed.await()
        return ClientFixture(client, socket, registry, logging, scope, events, collector)
    }

    private suspend fun awaitCondition(condition: () -> Boolean) {
        withTimeout(AWAIT_TIMEOUT) {
            while (!condition()) delay(5.milliseconds)
        }
    }

    private class ClientFixture(
        val client: WraythClient,
        val socket: ScriptedSocket,
        val registry: RecordingWindowRegistry,
        private val logging: LoggingRepository,
        private val scope: CoroutineScope,
        private val events: List<ClientEvent>,
        private val collector: Job,
    ) {
        inline fun <reified T : ClientEvent> hasEvent(): Boolean = synchronized(events) { events.any { it is T } }

        suspend fun close() {
            try {
                client.close()
            } finally {
                logging.close()
                collector.cancel()
                scope.cancel()
            }
        }
    }

    private companion object {
        val AWAIT_TIMEOUT = 10.seconds
    }
}
