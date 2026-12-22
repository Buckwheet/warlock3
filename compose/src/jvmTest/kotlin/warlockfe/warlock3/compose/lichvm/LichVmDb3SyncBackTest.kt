package warlockfe.warlock3.compose.lichvm

import io.ktor.client.HttpClient
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import warlockfe.warlock3.compose.GameConnectResult
import warlockfe.warlock3.compose.GameStarter
import warlockfe.warlock3.compose.LichVmAttemptResult
import warlockfe.warlock3.compose.LichVmCharacter
import warlockfe.warlock3.compose.LichVmConnectionAttempt
import warlockfe.warlock3.compose.LichVmSession
import warlockfe.warlock3.compose.LichVmSessionApi
import warlockfe.warlock3.compose.LichVmSocketAgent
import warlockfe.warlock3.compose.createLichVmGameHandle
import warlockfe.warlock3.compose.deleteTestDir
import warlockfe.warlock3.compose.lichvm.fixtures.AgentEvent
import warlockfe.warlock3.compose.lichvm.fixtures.AgentScript
import warlockfe.warlock3.compose.lichvm.fixtures.FakeLichVmAgent
import warlockfe.warlock3.compose.lichvm.fixtures.StopResponse
import warlockfe.warlock3.compose.lichvm.fixtures.withFakeLichVmAgent
import warlockfe.warlock3.compose.newLichVmHttpClient
import warlockfe.warlock3.compose.testAppContainer
import warlockfe.warlock3.core.lichvm.LichVmDb3SyncSettings
import warlockfe.warlock3.core.lichvm.LichVmDb3SyncWriter
import warlockfe.warlock3.core.lichvm.LichVmUploadPreparer
import warlockfe.warlock3.core.lichvm.LichVmUploads
import warlockfe.warlock3.core.prefs.LichVmSettings
import java.nio.file.Files
import java.nio.file.Path
import java.util.Base64
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

class LichVmDb3SyncBackTest {
    private lateinit var root: Path

    @BeforeTest
    fun setUp() {
        root = Files.createTempDirectory("lichvm-sync-back-test")
    }

    @AfterTest
    fun tearDown() {
        deleteTestDir(root)
    }

    @Test
    fun cleanStopSyncsDatabaseBackAndKeepsBackup() =
        syncTest { httpClient, scope, target, warnings ->
            val original = sqliteBytes("original")
            val remote = sqliteBytes("remote")
            Files.write(target, original)
            val script = AgentScript(stopResponse = StopResponse.Stopped(encode(remote)))

            withFakeLichVmAgent(script) { fake ->
                val agent = newAgent(fake, httpClient, scope, warnings)
                agent.configureSyncBack(
                    LichVmDb3SyncSettings(enabled = true, databasePath = target.toString()),
                    LichVmDb3SyncWriter(Dispatchers.IO),
                )
                startAgent(agent, fake)

                agent.close()

                awaitFileBytes(target, remote)
                assertContentEquals(original, Files.readAllBytes(target.resolveSibling("lich.db3.bak")))
                assertTrue(warnings.isEmpty(), "unexpected warnings: $warnings")
            }
        }

    @Test
    fun productionAgentSurfacesSyncWarningThroughAppContainer() =
        syncTest { httpClient, _, target, _ ->
            val original = sqliteBytes("original")
            Files.write(target, original)
            val container =
                testAppContainer(
                    dir = Files.createDirectories(root.resolve("production-wiring")),
                    ioDispatcher = Dispatchers.IO,
                    lichVmClientFactory = { httpClient },
                )
            val script =
                AgentScript(
                    stopResponse = StopResponse.Stopped(lichDb3Base64 = "not-a-valid-sqlite-payload"),
                )
            withFakeLichVmAgent(script) { fake ->
                container.createLichVmApi("https://lich.example.test")
                val agent = container.createLichVmSocketAgent()
                try {
                    agent.configureSyncBack(
                        LichVmDb3SyncSettings(enabled = true, databasePath = target.toString()),
                        LichVmDb3SyncWriter(Dispatchers.IO),
                    )
                    startAgent(agent, fake)

                    agent.close()

                    val warning = container.lichVmSyncWarnings.value.single()
                    assertTrue(warning.contains("lich.db3"), "warning did not reach UI state: $warning")
                    assertTrue(warning.contains("not changed", ignoreCase = true), "unexpected warning: $warning")
                    assertContentEquals(original, Files.readAllBytes(target))
                    assertFalse(Files.exists(target.resolveSibling("lich.db3.bak")))
                    container.dismissLichVmSyncWarning()
                    assertTrue(container.lichVmSyncWarnings.value.isEmpty())
                } finally {
                    runCatching { agent.abort() }
                    runCatching { container.close() }
                }
            }
        }

    @Test
    fun refusedHandoffLeavesLocalDatabaseAndBackupUntouched() =
        syncTest { httpClient, scope, _, _ ->
            val target = root.resolve("lich.db3")
            val original = sqliteBytes("original")
            val remote = sqliteBytes("remote")
            Files.write(target, original)
            val warnings = CopyOnWriteArrayList<String>()
            val container =
                testAppContainer(
                    dir = Files.createDirectories(root.resolve("app")),
                    ioDispatcher = Dispatchers.IO,
                )
            val script = AgentScript(stopResponse = StopResponse.Stopped(encode(remote)))
            withFakeLichVmAgent(script) { fake ->
                val agent = newAgent(fake, httpClient, scope, warnings)
                val attempt =
                    LichVmConnectionAttempt<Unit>(
                        api =
                            object : LichVmSessionApi {
                                override suspend fun createSession(settings: LichVmSettings): LichVmSession =
                                    LichVmSession(
                                        id = "session-1",
                                        websocketUrl = fake.url,
                                        token = FakeLichVmAgent.DEFAULT_TOKEN,
                                    )
                            },
                        settings =
                            LichVmSettings(
                                baseUrl = "https://lich.example.test",
                                controlToken = "test-control-token",
                            ),
                        login = { listOf("GAME=STORM", "GAMECODE=GS3", "KEY=test-key") },
                        createAgent = { agent },
                        createClient = { connectedAgent ->
                            createLichVmGameHandle(
                                agent = connectedAgent,
                                reconnect = { GameConnectResult.Failure("not tested here") },
                                starter = GameStarter { false },
                                warlockClientFactory = container.warlockClientFactory,
                                windowRegistryFactory = container.windowRegistryFactory,
                            )
                        },
                        uploadPreparer = LichVmUploadPreparer.NONE,
                        db3SyncHandler = LichVmDb3SyncWriter(Dispatchers.IO),
                        db3SyncSettings =
                            LichVmDb3SyncSettings(
                                enabled = true,
                                databasePath = target.toString(),
                            ),
                    )

                val result = attempt.connect(character = "TestCharacter", gameCode = "GS3", onStatus = {})

                assertIs<LichVmAttemptResult.Failure>(result)
                withTimeout(5_000) { fake.awaitStop() }
                withTimeout(5_000) { fake.awaitDisconnected() }
                assertTrue(fake.stopRequestCount >= 1)
                assertContentEquals(original, Files.readAllBytes(target))
                assertFalse(Files.exists(target.resolveSibling("lich.db3.bak")))
                assertTrue(warnings.isEmpty(), "unexpected warnings: $warnings")
            }
        }

    @Test
    fun stopTimeoutLeavesLocalDatabaseUnchangedAndWarns() =
        syncTest { httpClient, scope, target, warnings ->
            val original = sqliteBytes("original")
            Files.write(target, original)
            val script = AgentScript(stopResponse = StopResponse.NoReply)

            withFakeLichVmAgent(script) { fake ->
                val agent = newAgent(fake, httpClient, scope, warnings, stopAckTimeoutMillis = 100)
                agent.configureSyncBack(
                    LichVmDb3SyncSettings(enabled = true, databasePath = target.toString()),
                    LichVmDb3SyncWriter(Dispatchers.IO),
                )
                startAgent(agent, fake)

                agent.close()

                awaitWarnings(warnings)
                assertContentEquals(original, Files.readAllBytes(target))
                assertFalse(Files.exists(target.resolveSibling("lich.db3.bak")))
                assertTrue(warnings.single().contains("lich.db3"), "warning did not name lich.db3: $warnings")
                assertTrue(warnings.single().contains("not changed", ignoreCase = true), "warning was not explicit: $warnings")
            }
        }

    @Test
    fun abnormalDisconnectLeavesLocalDatabaseUnchangedAndWarns() =
        syncTest { httpClient, scope, target, warnings ->
            val original = sqliteBytes("original")
            Files.write(target, original)
            val script =
                AgentScript(
                    runningEvents = listOf(AgentEvent.Close),
                )

            withFakeLichVmAgent(script) { fake ->
                val agent = newAgent(fake, httpClient, scope, warnings)
                agent.configureSyncBack(
                    LichVmDb3SyncSettings(enabled = true, databasePath = target.toString()),
                    LichVmDb3SyncWriter(Dispatchers.IO),
                )
                startAgent(agent, fake)

                awaitWarnings(warnings)
                assertContentEquals(original, Files.readAllBytes(target))
                assertFalse(Files.exists(target.resolveSibling("lich.db3.bak")))
                assertTrue(warnings.single().contains("disconnected", ignoreCase = true), "unexpected warning: $warnings")
                assertTrue(warnings.single().contains("not changed", ignoreCase = true), "warning was not explicit: $warnings")
                agent.close()
            }
        }

    @Test
    fun unsolicitedStoppedLeavesLocalDatabaseAndBackupUntouched() =
        syncTest { httpClient, scope, target, warnings ->
            val original = sqliteBytes("original")
            val remote = sqliteBytes("remote")
            Files.write(target, original)
            val afterUnsolicited = CompletableDeferred<Unit>()
            val script =
                AgentScript(
                    runningEvents =
                        listOf(
                            AgentEvent.Stopped(lichDb3Base64 = encode(remote)),
                            AgentEvent.Log("after-unsolicited"),
                        ),
                    stopResponse = StopResponse.NoReply,
                )

            withFakeLichVmAgent(script) { fake ->
                val agent =
                    newAgent(
                        fake = fake,
                        httpClient = httpClient,
                        scope = scope,
                        warnings = warnings,
                        stopAckTimeoutMillis = 100,
                        onLog = { line -> if (line == "after-unsolicited") afterUnsolicited.complete(Unit) },
                    )
                agent.configureSyncBack(
                    LichVmDb3SyncSettings(enabled = true, databasePath = target.toString()),
                    LichVmDb3SyncWriter(Dispatchers.IO),
                )
                startAgent(agent, fake)
                withTimeout(5_000) { afterUnsolicited.await() }

                agent.close()

                awaitWarnings(warnings)
                assertContentEquals(original, Files.readAllBytes(target))
                assertFalse(Files.exists(target.resolveSibling("lich.db3.bak")))
                assertTrue(warnings.single().contains("not changed", ignoreCase = true), "warning was not explicit: $warnings")
            }
        }

    @Test
    fun mismatchedStoppedRequestIdLeavesLocalDatabaseAndBackupUntouched() =
        syncTest { httpClient, scope, target, warnings ->
            val original = sqliteBytes("original")
            val remote = sqliteBytes("remote")
            Files.write(target, original)
            val script =
                AgentScript(
                    stopResponse =
                        StopResponse.Stopped(
                            lichDb3Base64 = encode(remote),
                            requestId = "other-request",
                            echoRequestId = false,
                        ),
                )

            withFakeLichVmAgent(script) { fake ->
                val agent =
                    newAgent(
                        fake = fake,
                        httpClient = httpClient,
                        scope = scope,
                        warnings = warnings,
                        stopAckTimeoutMillis = 100,
                    )
                agent.configureSyncBack(
                    LichVmDb3SyncSettings(enabled = true, databasePath = target.toString()),
                    LichVmDb3SyncWriter(Dispatchers.IO),
                )
                startAgent(agent, fake)

                agent.close()

                awaitWarnings(warnings)
                assertContentEquals(original, Files.readAllBytes(target))
                assertFalse(Files.exists(target.resolveSibling("lich.db3.bak")))
                assertTrue(warnings.single().contains("not changed", ignoreCase = true), "warning was not explicit: $warnings")
            }
        }

    @Test
    fun invalidRemotePayloadLeavesLocalDatabaseUnchangedAndWarns() =
        syncTest { httpClient, scope, target, warnings ->
            val original = sqliteBytes("original")
            Files.write(target, original)
            val script = AgentScript(stopResponse = StopResponse.Stopped("not-a-valid-sqlite-payload"))

            withFakeLichVmAgent(script) { fake ->
                val agent = newAgent(fake, httpClient, scope, warnings)
                agent.configureSyncBack(
                    LichVmDb3SyncSettings(enabled = true, databasePath = target.toString()),
                    LichVmDb3SyncWriter(Dispatchers.IO),
                )
                startAgent(agent, fake)

                agent.close()

                awaitWarnings(warnings)
                assertContentEquals(original, Files.readAllBytes(target))
                assertFalse(Files.exists(target.resolveSibling("lich.db3.bak")))
                assertTrue(warnings.single().contains("not changed", ignoreCase = true), "warning was not explicit: $warnings")
            }
        }

    private fun syncTest(
        block: suspend (
            HttpClient,
            CoroutineScope,
            Path,
            CopyOnWriteArrayList<String>,
        ) -> Unit,
    ) = runBlocking {
        withTimeout(20_000) {
            val httpClient = newLichVmHttpClient(Dispatchers.IO)
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            try {
                block(httpClient, scope, root.resolve("lich.db3"), CopyOnWriteArrayList())
            } finally {
                scope.cancel()
                httpClient.close()
            }
        }
    }

    private fun newAgent(
        fake: FakeLichVmAgent,
        httpClient: HttpClient,
        scope: CoroutineScope,
        warnings: CopyOnWriteArrayList<String>,
        stopAckTimeoutMillis: Long = 5_000,
        onLog: (String) -> Unit = {},
    ) = LichVmSocketAgent(
        httpClient = { httpClient },
        scope = scope,
        onLog = onLog,
        requestId = { "request-1" },
        onSyncWarning = { warnings += it },
        stopAckTimeoutMillis = stopAckTimeoutMillis,
    )

    private suspend fun startAgent(
        agent: LichVmSocketAgent,
        fake: FakeLichVmAgent,
    ) {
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
                sal = listOf("GAME=STORM", "GAMECODE=GS3", "KEY=test-key"),
            ),
            LichVmUploads(),
        )
        agent.awaitStarted()
    }

    private suspend fun awaitFileBytes(
        path: Path,
        expected: ByteArray,
    ) {
        withTimeout(5_000) {
            while (true) {
                if (Files.exists(path) && Files.readAllBytes(path).contentEquals(expected)) return@withTimeout
                delay(10)
            }
        }
    }

    private suspend fun awaitWarnings(warnings: CopyOnWriteArrayList<String>) {
        withTimeout(5_000) {
            while (warnings.isEmpty()) delay(10)
        }
    }

    private fun encode(bytes: ByteArray): String = Base64.getEncoder().encodeToString(bytes)

    private fun sqliteBytes(label: String): ByteArray = SQLITE_HEADER + label.encodeToByteArray()

    private companion object {
        val SQLITE_HEADER = "SQLite format 3\u0000".encodeToByteArray()
    }
}
