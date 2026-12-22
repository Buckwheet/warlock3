package warlockfe.warlock3.compose

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.job
import kotlinx.coroutines.test.runTest
import warlockfe.warlock3.core.lichvm.LichVmLogFileHandler
import warlockfe.warlock3.core.lichvm.LichVmLogFileResult
import warlockfe.warlock3.core.lichvm.LichVmLogFileSettings
import warlockfe.warlock3.core.lichvm.LichVmUploadException
import warlockfe.warlock3.core.lichvm.LichVmUploadPreparer
import warlockfe.warlock3.core.lichvm.LichVmUploadSettings
import warlockfe.warlock3.core.lichvm.LichVmUploads
import warlockfe.warlock3.core.prefs.LichVmSettings
import warlockfe.warlock3.core.sge.ConnectionProxySettings
import warlockfe.warlock3.core.sge.SgeSettings
import warlockfe.warlock3.core.sge.StoredConnection
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

private fun lichVmSettings() = LichVmSettings(baseUrl = "https://lich.example.com", controlToken = "test-control-token")

class LichVmConnectUseCaseTest {
    @Test
    fun happyPathStartsAgentAndTransfersOwnership() =
        runTest {
            val fixture = Fixture()

            val result = fixture.connect()

            val success =
                assertIs<LichVmAttemptResult.Success<String>>(
                    result,
                )

            assertEquals("connected", success.value)

            assertEquals(
                listOf(
                    "sge",
                    "create",
                    "connect",
                    "start",
                    "started",
                    "client",
                ),
                fixture.events,
            )

            assertEquals(
                listOf(
                    "Logging in to SGE...",
                    "Starting cloud session... (can take 10–30 s)",
                    "Connecting to the game...",
                ),
                fixture.statuses,
            )

            val character = fixture.agent.character

            assertEquals("TestCharacter", character?.name)
            assertEquals("GS3", character?.gameCode)
            assertEquals("stormfront", character?.frontend)
            assertEquals(fixture.sal, character?.sal)

            assertFalse(fixture.agent.closed)
            assertFalse(fixture.clientClosed)
            assertTrue(fixture.api.deleted.isEmpty())
        }

    @Test
    fun createErrorsReturnFailureWithoutOpeningSocket() =
        runTest {
            val expected =
                mapOf(
                    401 to "authentication",
                    502 to "failed to start",
                    503 to "unavailable",
                    504 to "timed out",
                )

            for ((status, message) in expected) {
                val fixture = Fixture()

                fixture.api.onCreate = {
                    throw LichVmCreateException(status)
                }

                val failure =
                    assertIs<LichVmAttemptResult.Failure>(
                        fixture.connect(),
                    )

                assertTrue(
                    failure.message.contains(
                        message,
                        ignoreCase = true,
                    ),
                )

                assertEquals(
                    listOf("sge", "create"),
                    fixture.events,
                )

                assertTrue(fixture.api.deleted.isEmpty())
                assertFalse(fixture.agent.closed)
            }
        }

    @Test
    fun loginFailureDoesNotCreateSession() =
        runTest {
            val fixture = Fixture()

            fixture.onLogin = {
                error("Authentication failed")
            }

            assertIs<LichVmAttemptResult.Failure>(
                fixture.connect(),
            )

            assertEquals(listOf("sge"), fixture.events)
            assertTrue(fixture.api.deleted.isEmpty())
        }

    @Test
    fun loginUserMessageIsPreserved() =
        runTest {
            val fixture = Fixture()

            fixture.onLogin = {
                throw LichVmLoginException("No password saved for test-account")
            }

            val failure = assertIs<LichVmAttemptResult.Failure>(fixture.connect())

            assertEquals("No password saved for test-account", failure.message)
            assertEquals(listOf("sge"), fixture.events)
        }

    @Test
    fun emptySalDoesNotCreateSession() =
        runTest {
            val fixture = Fixture()

            fixture.onLogin = {
                emptyList()
            }

            assertIs<LichVmAttemptResult.Failure>(
                fixture.connect(),
            )

            assertEquals(listOf("sge"), fixture.events)
        }

    @Test
    fun agentErrorClosesSocketAndDeletesSession() =
        runTest {
            val fixture = Fixture()

            fixture.agent.onStarted = {
                throw LichVmAgentException()
            }

            val failure =
                assertIs<LichVmAttemptResult.Failure>(
                    fixture.connect(),
                )

            assertTrue(failure.message.contains("agent"))
            assertTrue(fixture.agent.closed)

            assertEquals(
                listOf("session-1"),
                fixture.api.deleted,
            )

            assertFalse("client" in fixture.events)
        }

    @Test
    fun websocketFailureDeletesSession() =
        runTest {
            val fixture = Fixture()

            fixture.agent.onConnect = {
                error("Socket unavailable")
            }

            assertIs<LichVmAttemptResult.Failure>(
                fixture.connect(),
            )

            assertTrue(fixture.agent.closed)

            assertEquals(
                listOf("session-1"),
                fixture.api.deleted,
            )

            assertFalse("start" in fixture.events)
            assertFalse("client" in fixture.events)
        }

    @Test
    fun cancellationAfterCreateDeletesSession() =
        runTest {
            val fixture = Fixture()
            val connecting = CompletableDeferred<Unit>()

            fixture.agent.onConnect = {
                connecting.complete(Unit)
                awaitCancellation()
            }

            val attempt =
                async {
                    fixture.connect()
                }

            connecting.await()

            attempt.cancelAndJoin()

            assertTrue(attempt.isCancelled)
            assertTrue(fixture.agent.closed)

            assertEquals(
                listOf("session-1"),
                fixture.api.deleted,
            )
        }

    @Test
    fun cancellationWhileAwaitingStartedDeletesSession() =
        runTest {
            val fixture = Fixture()
            val waiting = CompletableDeferred<Unit>()

            fixture.agent.onStarted = {
                waiting.complete(Unit)
                awaitCancellation()
            }

            val attempt =
                async {
                    fixture.connect()
                }

            waiting.await()

            attempt.cancelAndJoin()

            assertTrue(attempt.isCancelled)
            assertTrue(fixture.agent.closed)

            assertEquals(
                listOf("session-1"),
                fixture.api.deleted,
            )

            assertFalse("client" in fixture.events)
        }

    @Test
    fun cancellationAtCreateReturnBoundaryDeletesSession() =
        runTest {
            val fixture = Fixture()

            fixture.api.onCreate = {
                currentCoroutineContext().job.cancel()
                fixture.session
            }

            val attempt =
                async {
                    fixture.connect()
                }

            attempt.join()

            assertTrue(attempt.isCancelled)

            assertEquals(
                listOf("session-1"),
                fixture.api.deleted,
            )

            assertFalse("connect" in fixture.events)
        }

    @Test
    fun cancellationBeforeSessionIdIsKnownDoesNotInventDelete() =
        runTest {
            val fixture = Fixture()
            val creating = CompletableDeferred<Unit>()

            fixture.api.onCreate = {
                creating.complete(Unit)
                awaitCancellation()
            }

            val attempt =
                async {
                    fixture.connect()
                }

            creating.await()

            attempt.cancelAndJoin()

            assertTrue(attempt.isCancelled)
            assertTrue(fixture.api.deleted.isEmpty())
            assertFalse("connect" in fixture.events)
        }

    @Test
    fun clientInitializationFailureCleansUpSession() =
        runTest {
            val fixture = Fixture()

            fixture.onClient = {
                error("Client initialization failed")
            }

            assertIs<LichVmAttemptResult.Failure>(
                fixture.connect(),
            )

            assertTrue(fixture.agent.closed)

            assertEquals(
                listOf("session-1"),
                fixture.api.deleted,
            )
        }

    @Test
    fun cancellationAtHandoffKeepsClientAndSession() =
        runTest {
            val fixture = Fixture()

            fixture.onClient = {
                currentCoroutineContext().job.cancel()
            }

            val attempt =
                async {
                    fixture.connect()
                }

            attempt.join()

            assertTrue(attempt.isCancelled)
            // The handle was returned: the game was published before cancellation, so it stays ours
            // (the game's), and nothing is closed or deleted here.
            assertFalse(fixture.clientClosed)
            assertFalse(fixture.agent.closed)
            assertTrue(fixture.api.deleted.isEmpty())
        }

    @Test
    fun cancellationBeforeClientIsReturnedCleansUpSession() =
        runTest {
            val fixture = Fixture()

            fixture.onClient = {
                throw kotlinx.coroutines.CancellationException("cancelled while initializing")
            }

            val attempt =
                async {
                    fixture.connect()
                }

            attempt.join()

            assertTrue(attempt.isCancelled)
            assertFalse(fixture.clientClosed)
            assertTrue(fixture.agent.closed)
            assertEquals(listOf("session-1"), fixture.api.deleted)
        }

    @Test
    fun cancellationWhileCleanupDeleteIsPendingThrowsCancellationInsteadOfReturningFailure() =
        runTest {
            val fixture = Fixture()
            val deleting = CompletableDeferred<Unit>()
            val releaseDelete = CompletableDeferred<Unit>()

            fixture.agent.onStarted = {
                throw LichVmAgentException()
            }
            fixture.api.onDelete = {
                deleting.complete(Unit)
                releaseDelete.await()
            }

            var returned: LichVmAttemptResult<String>? = null
            var caughtCancellation = false
            val attempt =
                async {
                    try {
                        returned = fixture.connect()
                    } catch (e: CancellationException) {
                        caughtCancellation = true
                        throw e
                    }
                }

            deleting.await()
            attempt.cancel()
            releaseDelete.complete(Unit)
            attempt.join()

            assertTrue(attempt.isCancelled)
            assertTrue(caughtCancellation)
            assertEquals(null, returned)
            assertTrue(fixture.agent.closed)
            assertEquals(listOf("session-1"), fixture.api.deleted)
        }

    @Test
    fun socketCleanupFailureDoesNotPreventDelete() =
        runTest {
            val fixture = Fixture()

            fixture.agent.onStarted = {
                throw LichVmAgentException()
            }

            fixture.agent.onClose = {
                error("Close failed")
            }

            assertIs<LichVmAttemptResult.Failure>(
                fixture.connect(),
            )

            assertEquals(
                listOf("session-1"),
                fixture.api.deleted,
            )
        }

    @Test
    fun deleteFailureDoesNotReplaceOriginalError() =
        runTest {
            val fixture = Fixture()

            fixture.agent.onStarted = {
                throw LichVmAgentException()
            }

            fixture.api.onDelete = {
                error("Cleanup failed")
            }

            val failure =
                assertIs<LichVmAttemptResult.Failure>(
                    fixture.connect(),
                )

            assertTrue(failure.message.contains("agent"))
        }

    @Test
    fun errorAndStatusMessagesDoNotExposeSecrets() =
        runTest {
            val fixture = Fixture()

            val secrets =
                listOf(
                    "fake-control-secret",
                    "fake-session-secret",
                    "fake-sge-key",
                    "fake-playnet-password",
                )

            fixture.agent.onConnect = {
                error(secrets.joinToString())
            }

            val failure =
                assertIs<LichVmAttemptResult.Failure>(
                    fixture.connect(),
                )

            val output =
                (fixture.statuses + failure.message)
                    .joinToString("\n")

            for (secret in secrets) {
                assertFalse(output.contains(secret))
            }

            assertFalse(output.contains("KEY="))
        }

    @Test
    fun useCaseReconnectRunsAFreshLoginSessionAndAgent() =
        runTest {
            val salByAttempt =
                listOf(
                    listOf("GAME=GS3", "KEY=fake-sge-key-1"),
                    listOf("GAME=GS3", "KEY=fake-sge-key-2"),
                )
            val sessionByAttempt =
                listOf(
                    LichVmSession("session-1", "wss://example.invalid/one", "token-1"),
                    LichVmSession("session-2", "wss://example.invalid/two", "token-2"),
                )
            var logins = 0
            var creates = 0
            val agents = mutableListOf<FakeAgent>()
            val events = mutableListOf<String>()
            val reconnects = mutableListOf<suspend () -> GameConnectResult>()
            val useCase =
                LichVmConnectUseCase(
                    api =
                        object : LichVmSessionApi {
                            override suspend fun createSession(settings: LichVmSettings): LichVmSession {
                                events += "create-${creates + 1}"
                                val session = sessionByAttempt[creates++]
                                return LichVmSession(session.id, session.websocketUrl, session.token) {
                                    events += "delete-${session.id}"
                                }
                            }
                        },
                    settingsProvider = { lichVmSettings() },
                    uploadPreparer = LichVmUploadPreparer.NONE,
                    authenticate = { _, _, _ ->
                        events += "sge-${logins + 1}"
                        salByAttempt[logins++]
                    },
                    createAgent = {
                        FakeAgent(events).also {
                            agents += it
                            events += "agent-${agents.size}"
                        }
                    },
                    createGame = { _, reconnect, _ ->
                        reconnects += reconnect
                        events += "client"
                        LichVmClientHandle(Unit) {}
                    },
                )
            val connection =
                StoredConnection(
                    id = "gs3:test",
                    name = "Test",
                    username = "acct",
                    password = "pw",
                    character = "TestCharacter",
                    code = "GS3",
                    proxySettings = ConnectionProxySettings.NONE,
                    lichVm = true,
                )
            val settings = SgeSettings(host = "127.0.0.1", port = 1, certificate = ByteArray(0), secure = false)
            val starter = GameStarter { true }

            assertEquals(
                GameConnectResult.Started,
                useCase(settings, connection, "pw", starter),
            )
            assertEquals(
                GameConnectResult.Started,
                reconnects.single().invoke(),
            )

            assertEquals(2, logins)
            assertEquals(2, creates)
            assertEquals(2, agents.size)
            assertFalse(agents[0] === agents[1])
            assertEquals(salByAttempt[0], agents[0].character?.sal)
            assertEquals(salByAttempt[1], agents[1].character?.sal)
            assertFalse(agents[1].character?.sal?.any { it.contains("fake-sge-key-1") } == true)
            assertTrue("delete-session-1" !in events)
        }

    @Test
    fun useCaseReconnectReadsAndValidatesFreshSettings() =
        runTest {
            var currentSettings = lichVmSettings()
            val createdSettings = mutableListOf<LichVmSettings>()
            var creates = 0
            var logins = 0
            val reconnects = mutableListOf<suspend () -> GameConnectResult>()
            val useCase =
                LichVmConnectUseCase(
                    api =
                        object : LichVmSessionApi {
                            override suspend fun createSession(settings: LichVmSettings): LichVmSession {
                                createdSettings += settings
                                val id = "session-${++creates}"
                                return LichVmSession(id, "wss://example.invalid/$id", "token-$creates")
                            }
                        },
                    settingsProvider = { currentSettings },
                    uploadPreparer = LichVmUploadPreparer.NONE,
                    authenticate = { _, _, _ ->
                        logins++
                        listOf("GAME=GS3", "KEY=fake-key-$logins")
                    },
                    createAgent = { FakeAgent(mutableListOf()) },
                    createGame = { _, reconnect, _ ->
                        reconnects += reconnect
                        LichVmClientHandle(Unit) {}
                    },
                )
            val connection =
                StoredConnection(
                    id = "gs3:test",
                    name = "Test",
                    username = "acct",
                    password = "pw",
                    character = "TestCharacter",
                    code = "GS3",
                    proxySettings = ConnectionProxySettings.NONE,
                    lichVm = true,
                )
            val settings = SgeSettings(host = "127.0.0.1", port = 1, certificate = ByteArray(0), secure = false)
            val starter = GameStarter { true }

            assertEquals(GameConnectResult.Started, useCase(settings, connection, "pw", starter))
            assertEquals(listOf(lichVmSettings()), createdSettings)

            val changed = LichVmSettings(baseUrl = "https://two.example.com", controlToken = "new-control-token")
            currentSettings = changed
            assertEquals(GameConnectResult.Started, reconnects.single().invoke())
            assertEquals(listOf(lichVmSettings(), changed), createdSettings)
            assertEquals(2, logins)

            currentSettings = LichVmSettings()
            val cleared = assertIs<GameConnectResult.Failure>(reconnects.last().invoke())
            assertTrue(cleared.message.contains("Settings"))
            assertEquals(2, creates)
            assertEquals(2, logins)

            currentSettings = LichVmSettings(baseUrl = "not-a-url", controlToken = "new-control-token")
            assertIs<GameConnectResult.Failure>(reconnects.last().invoke())
            assertEquals(2, creates)
            assertEquals(2, logins)

            currentSettings = LichVmSettings(baseUrl = "http://:8080", controlToken = "new-control-token")
            assertIs<GameConnectResult.Failure>(reconnects.last().invoke())
            assertEquals(2, creates)
            assertEquals(2, logins)

            currentSettings = LichVmSettings(baseUrl = "https://:8443", controlToken = "new-control-token")
            assertIs<GameConnectResult.Failure>(reconnects.last().invoke())
            assertEquals(2, creates)
            assertEquals(2, logins)
        }

    @Test
    fun enabledUploadsArePreparedBeforeLoginAndPassedToAgent() =
        runTest {
            val preparer =
                FakeLichVmUploadPreparer(
                    result =
                        LichVmUploads(
                            scriptsTarGzB64 = "scripts-payload",
                            lichDb3B64 = "database-payload",
                        ),
                )
            val fixture =
                Fixture(
                    uploadPreparer = preparer,
                    uploadSettings =
                        LichVmUploadSettings(
                            uploadScripts = true,
                            uploadDatabase = true,
                            scriptsDirectory = "/local/scripts",
                            databasePath = "/local/data/lich.db3",
                        ),
                )

            assertIs<LichVmAttemptResult.Success<String>>(fixture.connect())

            assertEquals(
                listOf("sge", "create", "connect", "start", "started", "client"),
                fixture.events,
            )
            assertEquals(1, preparer.calls)
            assertEquals(
                LichVmUploadSettings(
                    uploadScripts = true,
                    uploadDatabase = true,
                    scriptsDirectory = "/local/scripts",
                    databasePath = "/local/data/lich.db3",
                ),
                preparer.receivedSettings,
            )
            assertEquals("scripts-payload", fixture.agent.uploads?.scriptsTarGzB64)
            assertEquals("database-payload", fixture.agent.uploads?.lichDb3B64)
        }

    @Test
    fun disabledUploadsSendNeitherPayload() =
        runTest {
            val preparer = FakeLichVmUploadPreparer(result = LichVmUploads())
            val fixture = Fixture(uploadPreparer = preparer)

            assertIs<LichVmAttemptResult.Success<String>>(fixture.connect())

            assertEquals(1, preparer.calls)
            assertEquals(LichVmUploadSettings(), preparer.receivedSettings)
            assertNull(fixture.agent.uploads?.scriptsTarGzB64)
            assertNull(fixture.agent.uploads?.lichDb3B64)
        }

    @Test
    fun preparationFailurePreventsLoginAndSessionCreation() =
        runTest {
            val preparer =
                FakeLichVmUploadPreparer(
                    failure = LichVmUploadException("The configured lich.db3 is not a valid SQLite database."),
                )
            val fixture = Fixture(uploadPreparer = preparer)

            val failure = assertIs<LichVmAttemptResult.Failure>(fixture.connect())

            assertEquals("The configured lich.db3 is not a valid SQLite database.", failure.message)
            assertEquals(1, preparer.calls)
            assertTrue(fixture.events.isEmpty())
            assertTrue(fixture.api.deleted.isEmpty())
            assertFalse(fixture.agent.closed)
        }

    @Test
    fun preparationCancellationStopsBeforeLoginAndSessionCreation() =
        runTest {
            val preparing = CompletableDeferred<Unit>()
            val preparer =
                FakeLichVmUploadPreparer(
                    onPrepare = {
                        preparing.complete(Unit)
                        awaitCancellation()
                    },
                )
            val fixture = Fixture(uploadPreparer = preparer)
            val attempt = async { fixture.connect() }

            preparing.await()
            attempt.cancelAndJoin()

            assertTrue(attempt.isCancelled)
            assertTrue(fixture.events.isEmpty())
            assertTrue(fixture.api.deleted.isEmpty())
            assertFalse(fixture.agent.closed)
        }

    @Test
    fun useCaseConfiguresLogFileWriterFromSettings() =
        runTest {
            val handler =
                object : LichVmLogFileHandler {
                    override suspend fun write(
                        settings: LichVmLogFileSettings,
                        path: String,
                        dataB64: String,
                    ): LichVmLogFileResult = LichVmLogFileResult.Written
                }
            val agent = FakeAgent(mutableListOf())
            val useCase =
                LichVmConnectUseCase(
                    api =
                        object : LichVmSessionApi {
                            override suspend fun createSession(settings: LichVmSettings): LichVmSession =
                                LichVmSession("session-1", "wss://example.invalid/session", "token-1")
                        },
                    settingsProvider = {
                        lichVmSettings().copy(lichLogsDir = "  /local/lich/logs  ")
                    },
                    uploadPreparer = LichVmUploadPreparer.NONE,
                    authenticate = { _, _, _ -> listOf("GAME=GS3", "KEY=fake-key") },
                    createAgent = { agent },
                    createGame = { _, _, _ -> LichVmClientHandle(Unit) {} },
                    logFileHandler = handler,
                )
            val connection =
                StoredConnection(
                    id = "gs3:test",
                    name = "Test",
                    username = "acct",
                    password = "pw",
                    character = "TestCharacter",
                    code = "GS3",
                    proxySettings = ConnectionProxySettings.NONE,
                    lichVm = true,
                )
            val sgeSettings = SgeSettings(host = "127.0.0.1", port = 1, certificate = ByteArray(0), secure = false)

            assertEquals(
                GameConnectResult.Started,
                useCase(sgeSettings, connection, "pw", GameStarter { true }),
            )
            assertEquals(LichVmLogFileSettings("/local/lich/logs"), agent.logFileSettings)
            assertTrue(agent.logFileHandler === handler)
        }

    @Test
    fun useCaseResolvesUploadSettingsFromConnectionSettings() =
        runTest {
            val preparer = FakeLichVmUploadPreparer()
            val useCase =
                LichVmConnectUseCase(
                    api =
                        object : LichVmSessionApi {
                            override suspend fun createSession(settings: LichVmSettings): LichVmSession =
                                LichVmSession("session-1", "wss://example.invalid/session", "token-1")
                        },
                    settingsProvider = {
                        LichVmSettings(
                            baseUrl = "https://lich.example.com",
                            controlToken = "test-control-token",
                            uploadScripts = true,
                            uploadDatabase = false,
                            scriptsDirectoryOverride = "  /local/scripts  ",
                            databasePathOverride = "  ",
                        )
                    },
                    uploadPreparer = preparer,
                    authenticate = { _, _, _ -> listOf("GAME=GS3", "KEY=fake-key") },
                    createAgent = { FakeAgent(mutableListOf()) },
                    createGame = { _, _, _ -> LichVmClientHandle(Unit) {} },
                )
            val connection =
                StoredConnection(
                    id = "gs3:test",
                    name = "Test",
                    username = "acct",
                    password = "pw",
                    character = "TestCharacter",
                    code = "GS3",
                    proxySettings = ConnectionProxySettings.NONE,
                    lichVm = true,
                )
            val sgeSettings = SgeSettings(host = "127.0.0.1", port = 1, certificate = ByteArray(0), secure = false)

            assertEquals(
                GameConnectResult.Started,
                useCase(sgeSettings, connection, "pw", GameStarter { true }),
            )
            assertEquals(
                LichVmUploadSettings(
                    uploadScripts = true,
                    uploadDatabase = false,
                    scriptsDirectory = "/local/scripts",
                    databasePath = null,
                ),
                preparer.receivedSettings,
            )
        }

    @Test
    fun reconnectPreparesUploadsAgainFromCurrentSettings() =
        runTest {
            var currentSettings =
                LichVmSettings(
                    baseUrl = "https://lich.example.com",
                    controlToken = "test-control-token",
                    uploadScripts = true,
                    scriptsDirectoryOverride = "/local/scripts-one",
                )
            val preparer = FakeLichVmUploadPreparer()
            val agents = mutableListOf<FakeAgent>()
            val reconnects = mutableListOf<suspend () -> GameConnectResult>()
            val useCase =
                LichVmConnectUseCase(
                    api =
                        object : LichVmSessionApi {
                            private var counter = 0

                            override suspend fun createSession(settings: LichVmSettings): LichVmSession {
                                val id = "session-${++counter}"
                                return LichVmSession(id, "wss://example.invalid/$id", "token-$counter")
                            }
                        },
                    settingsProvider = { currentSettings },
                    uploadPreparer = preparer,
                    authenticate = { _, _, _ -> listOf("GAME=GS3", "KEY=fake-key") },
                    createAgent = {
                        FakeAgent(mutableListOf()).also { agents += it }
                    },
                    createGame = { _, reconnect, _ ->
                        reconnects += reconnect
                        LichVmClientHandle(Unit) {}
                    },
                )
            val connection =
                StoredConnection(
                    id = "gs3:test",
                    name = "Test",
                    username = "acct",
                    password = "pw",
                    character = "TestCharacter",
                    code = "GS3",
                    proxySettings = ConnectionProxySettings.NONE,
                    lichVm = true,
                )
            val sgeSettings = SgeSettings(host = "127.0.0.1", port = 1, certificate = ByteArray(0), secure = false)
            val starter = GameStarter { true }

            assertEquals(GameConnectResult.Started, useCase(sgeSettings, connection, "pw", starter))
            assertEquals(1, preparer.calls)
            assertEquals("/local/scripts-one", preparer.receivedSettings?.scriptsDirectory)

            currentSettings = currentSettings.copy(scriptsDirectoryOverride = "/local/scripts-two")
            assertEquals(GameConnectResult.Started, reconnects.single().invoke())

            assertEquals(2, preparer.calls)
            assertEquals("/local/scripts-two", preparer.receivedSettings?.scriptsDirectory)
            assertEquals(2, agents.size)
        }

    private class Fixture(
        uploadPreparer: LichVmUploadPreparer = LichVmUploadPreparer.NONE,
        uploadSettings: LichVmUploadSettings = LichVmUploadSettings(),
    ) {
        val events = mutableListOf<String>()
        val statuses = mutableListOf<String>()

        val sal =
            listOf(
                "GAME=GS3",
                "KEY=fake-sge-key",
            )

        val session =
            LichVmSession(
                id = "session-1",
                websocketUrl = "wss://example.invalid/session",
                token = "fake-session-secret",
            )

        val api = FakeApi(events, session)
        val agent = FakeAgent(events)

        var clientClosed = false
        var onLogin: suspend () -> List<String> = { sal }
        var onClient: suspend () -> Unit = {}

        private val attempt =
            LichVmConnectionAttempt(
                api = api,
                settings = lichVmSettings(),
                login = {
                    events += "sge"
                    onLogin()
                },
                createAgent = { agent },
                createClient = {
                    events += "client"

                    onClient()

                    LichVmClientHandle(
                        value = "connected",
                        close = {
                            clientClosed = true
                        },
                    )
                },
                uploadPreparer = uploadPreparer,
                uploadSettings = uploadSettings,
            )

        suspend fun connect(): LichVmAttemptResult<String> =
            attempt.connect(
                character = "TestCharacter",
                gameCode = "GS3",
                onStatus = { statuses += it },
            )
    }

    private class FakeLichVmUploadPreparer(
        private val result: LichVmUploads = LichVmUploads(),
        private val failure: LichVmUploadException? = null,
        private val onPrepare: suspend () -> Unit = {},
    ) : LichVmUploadPreparer {
        var calls = 0
            private set

        var receivedSettings: LichVmUploadSettings? = null
            private set

        override suspend fun prepare(settings: LichVmUploadSettings): LichVmUploads {
            calls++
            receivedSettings = settings
            onPrepare()
            failure?.let { throw it }
            return result
        }
    }

    private class FakeApi(
        private val events: MutableList<String>,
        session: LichVmSession,
    ) : LichVmSessionApi {
        val deleted = mutableListOf<String>()

        var onCreate: suspend () -> LichVmSession = {
            session
        }

        var onDelete: suspend () -> Unit = {}

        override suspend fun createSession(settings: LichVmSettings): LichVmSession {
            events += "create"

            val created = onCreate()

            return LichVmSession(created.id, created.websocketUrl, created.token) {
                events += "delete"
                deleted += created.id
                onDelete()
            }
        }
    }

    private class FakeAgent(
        private val events: MutableList<String>,
    ) : LichVmAgent {
        var character: LichVmCharacter? = null
        var uploads: LichVmUploads? = null
        var logFileSettings: LichVmLogFileSettings? = null
        var logFileHandler: LichVmLogFileHandler? = null
        var closed = false

        var onConnect: suspend () -> Unit = {}
        var onStarted: suspend () -> Unit = {}
        var onClose: suspend () -> Unit = {}

        override suspend fun connect(session: LichVmSession) {
            events += "connect"

            onConnect()
        }

        override suspend fun start(
            character: LichVmCharacter,
            uploads: LichVmUploads,
        ) {
            events += "start"

            this.character = character
            this.uploads = uploads
        }

        override suspend fun configureLogFiles(
            settings: LichVmLogFileSettings,
            handler: LichVmLogFileHandler,
        ) {
            logFileSettings = settings
            logFileHandler = handler
        }

        override suspend fun awaitStarted() {
            events += "started"

            onStarted()
        }

        override suspend fun close() {
            events += "close"
            closed = true

            onClose()
        }
    }
}
