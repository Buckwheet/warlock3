import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.io.files.SystemFileSystem
import warlockfe.warlock3.core.client.WarlockProxy
import warlockfe.warlock3.core.prefs.SettingsProblems
import warlockfe.warlock3.core.prefs.config.ClientConfigStore
import warlockfe.warlock3.core.prefs.repositories.CharacterRepository
import warlockfe.warlock3.core.prefs.repositories.ClientSettingRepository
import warlockfe.warlock3.core.prefs.repositories.LoggingRepository
import warlockfe.warlock3.core.util.WarlockDirs
import warlockfe.warlock3.wrayth.network.WraythClient
import java.nio.file.Files
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

class WraythWebUiUrlTests {
    private class FakeProxy : WarlockProxy {
        private val stdout = Channel<String>(Channel.UNLIMITED)
        override val isAlive: Boolean = true
        override val stdOut: Flow<String> = stdout.receiveAsFlow()
        override val stdErr: Flow<String> = emptyFlow()

        fun emit(line: String) {
            check(stdout.trySend(line).isSuccess)
        }

        fun stopOutput() {
            stdout.close()
        }

        override fun close() {
            stdout.close()
        }
    }

    private suspend fun WraythClient.awaitUrl(value: String?) {
        withTimeout(10.seconds) { webUiUrl.first { it == value } }
    }

    private fun <T> withClient(block: suspend (WraythClient) -> T): T =
        runBlocking {
            val dir = Files.createTempDirectory("wrayth-webui-url").toString()
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            val configStore = ClientConfigStore(dir, SystemFileSystem)
            configStore.mutateClient { it.copy(logType = "NONE") }
            val dirs = WarlockDirs(homeDir = dir, dataDir = dir, configDir = dir, logDir = dir)
            val settings = ClientSettingRepository(InMemoryClientSettingDao(), configStore, dirs, SettingsProblems(dir))
            val client =
                WraythClient(
                    characterRepository = CharacterRepository(configStore),
                    windowRegistry = RecordingWindowRegistry(),
                    fileLogging = LoggingRepository(settings, scope),
                    ioDispatcher = Dispatchers.IO,
                    socket = ScriptedSocket(emptyList()),
                    commandListStore = null,
                )
            try {
                block(client)
            } finally {
                runCatching { client.close() }
                scope.cancel()
            }
        }

    @Test
    fun proxyOutputPublishesTheLoopbackWebUiUrl() =
        withClient { client ->
            val proxy = FakeProxy()
            client.setProxy(proxy)
            proxy.emit("WARLOCK_WEBUI_URL=ws://127.0.0.1:4567/ws")
            client.awaitUrl("ws://127.0.0.1:4567/ws")
        }

    @Test
    fun thePublishedUrlClearsWhenTheProxyOutputEnds() =
        withClient { client ->
            val proxy = FakeProxy()
            client.setProxy(proxy)
            proxy.emit("WARLOCK_WEBUI_URL=ws://127.0.0.1:4567/ws")
            client.awaitUrl("ws://127.0.0.1:4567/ws")
            proxy.stopOutput()
            client.awaitUrl(null)
        }

    @Test
    fun replacingTheProxyClearsTheOldUrlAndIgnoresTheRetiringOutput() =
        withClient { client ->
            val old = FakeProxy()
            val replacement = FakeProxy()
            val lines = Channel<String>(Channel.UNLIMITED)
            val collector =
                CoroutineScope(Dispatchers.Unconfined).launch(start = CoroutineStart.UNDISPATCHED) {
                    client.streamLines("scriptoutput").collect { lines.trySend(it.text) }
                }
            try {
                client.setProxy(old)
                old.emit("WARLOCK_WEBUI_URL=ws://127.0.0.1:1111/ws")
                client.awaitUrl("ws://127.0.0.1:1111/ws")

                client.setProxy(replacement)
                client.awaitUrl(null)

                // A line from the retired proxy's output must not republish its endpoint.
                old.emit("WARLOCK_WEBUI_URL=ws://127.0.0.1:2222/ws")
                // Its URL is gone, and the replacement still publishes its own.
                replacement.emit("WARLOCK_WEBUI_URL=ws://127.0.0.1:3333/ws")
                client.awaitUrl("ws://127.0.0.1:3333/ws")
                assertEquals("ws://127.0.0.1:3333/ws", client.webUiUrl.value)

                replacement.emit("replacement output")
                withTimeout(10.seconds) {
                    while (true) {
                        val line = lines.receive()
                        if (line == "replacement output") break
                    }
                }
                assertEquals("ws://127.0.0.1:3333/ws", client.webUiUrl.value)
            } finally {
                collector.cancel()
            }
        }

    @Test
    fun closingTheClientClearsThePublishedUrl() =
        withClient { client ->
            val proxy = FakeProxy()
            client.setProxy(proxy)
            proxy.emit("WARLOCK_WEBUI_URL=ws://127.0.0.1:4567/ws")
            client.awaitUrl("ws://127.0.0.1:4567/ws")
            client.close()
            client.awaitUrl(null)
        }

    @Test
    fun closingTheClientRetiresAnAnnouncementAlreadyInFlight() =
        withClient { client ->
            val proxy = FakeProxy()
            client.setProxy(proxy)
            val inCommit = CountDownLatch(1)
            val release = CountDownLatch(1)
            val attemptFinished = CountDownLatch(1)
            client.beforeProxyWebUiCommit = {
                inCommit.countDown()
                assertTrue(release.await(10, TimeUnit.SECONDS))
            }
            client.afterProxyWebUiCommit = { attemptFinished.countDown() }
            try {
                // The collector snapshots the generation and parks at the commit gate.
                proxy.emit("WARLOCK_WEBUI_URL=ws://127.0.0.1:4568/ws")
                assertTrue(inCommit.await(10, TimeUnit.SECONDS))

                client.close()
                release.countDown()
                assertTrue(attemptFinished.await(10, TimeUnit.SECONDS))

                // Retirement changed the generation the snapshot guarded, so the commit was rejected.
                assertNull(client.webUiUrl.value)
            } finally {
                release.countDown()
                client.beforeProxyWebUiCommit = null
                client.afterProxyWebUiCommit = null
            }
        }
}
