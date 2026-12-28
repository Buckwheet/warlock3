import co.touchlab.kermit.LogWriter
import co.touchlab.kermit.Logger
import co.touchlab.kermit.Severity
import io.ktor.utils.io.ByteChannel
import io.ktor.utils.io.ByteReadChannel
import io.ktor.utils.io.InternalAPI
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.ReceiveChannel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.io.Buffer
import kotlinx.io.Source
import warlockfe.warlock3.core.client.JavaProxy
import warlockfe.warlock3.core.network.SocketConnection
import warlockfe.warlock3.core.sge.AutoConnectResult
import warlockfe.warlock3.core.sge.ConnectionProxySettings
import warlockfe.warlock3.core.sge.SgeError
import warlockfe.warlock3.core.sge.SgeEvent
import warlockfe.warlock3.core.sge.SgeSettings
import warlockfe.warlock3.core.sge.SimuGameCredentials
import warlockfe.warlock3.core.sge.StoredConnection
import warlockfe.warlock3.core.util.SharedDispatchers
import warlockfe.warlock3.wrayth.network.SgeClientImpl
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

private val TIMEOUT = 5.seconds

private const val SESSION_KEY = "unique-test-session-secret-152"
private const val LOGIN_KEY = "unique-test-login-secret-152"
private const val TEST_PASSWORD = "unique-test-password-152"

private const val LOGIN_RESPONSE = "A\tExample\tOK\t$LOGIN_KEY"

private const val READY_RESPONSE =
    "L\tOK" +
        "\tGAMEHOST=gs3.example.test" +
        "\tGAMEPORT=4900" +
        "\tKEY=$SESSION_KEY" +
        "\tGAME=STORM" +
        "\tGAMECODE=GS3" +
        "\tCHARACTER=Example"

private val malformedResponses =
    listOf(
        READY_RESPONSE.replace("\tGAME=STORM", ""),
        READY_RESPONSE.replace("\tGAMECODE=GS3", ""),
        READY_RESPONSE.replace("\tKEY=$SESSION_KEY", ""),
        READY_RESPONSE.replace("\tGAMEHOST=gs3.example.test", ""),
        READY_RESPONSE.replace("\tGAMEPORT=4900", ""),
        READY_RESPONSE.replace("GAMEPORT=4900", "GAMEPORT=65536"),
        READY_RESPONSE.replace("GAMEPORT=4900", "GAMEPORT=invalid"),
        READY_RESPONSE.replace("GAMECODE=GS3", "GAMECODE=gs3"),
        READY_RESPONSE.replace("GAME=STORM", "GAME=storm"),
        "$READY_RESPONSE\tbad-name=value",
    )

class SgeClientImplTest {
    private fun assertLaunchCredentials(credentials: SimuGameCredentials) {
        assertEquals("gs3.example.test", credentials.host)
        assertEquals(4900, credentials.port)
        assertEquals(SESSION_KEY, credentials.key)

        val expected =
            setOf(
                "GAMEHOST=gs3.example.test",
                "GAMEPORT=4900",
                "KEY=$SESSION_KEY",
                "GAME=STORM",
                "GAMECODE=GS3",
                "CHARACTER=Example",
            )

        assertEquals(expected.size, credentials.salLines.size)
        assertEquals(expected, credentials.salLines.toSet())
    }

    private fun loginAndSelectCharacter(
        response: String,
        check: suspend (SgeEvent.SgeReadyToPlayEvent) -> Unit,
    ) = runBlocking {
        withClient({ line ->
            when {
                line.startsWith("A\t") -> LOGIN_RESPONSE
                line.startsWith("L\t") -> response
                else -> null
            }
        }) { client, port, events, _ ->
            assertTrue(
                withTimeout(TIMEOUT) {
                    client.connect(SgeSettings("127.0.0.1", port, ByteArray(0), secure = false))
                },
            )
            client.login("Example", TEST_PASSWORD)
            assertIs<SgeEvent.SgeLoginSucceededEvent>(withTimeout(TIMEOUT) { events.receive() })
            client.selectCharacter("Example")
            val event = withTimeout(TIMEOUT) { events.receive() }
            assertIs<SgeEvent.SgeReadyToPlayEvent>(event)
            check(event)
        }
    }

    private fun rejectsMalformedResponse(response: String) =
        runBlocking {
            withClient({ line ->
                when {
                    line.startsWith("A\t") -> LOGIN_RESPONSE
                    line.startsWith("L\t") -> response
                    else -> null
                }
            }) { client, port, events, _ ->
                assertTrue(
                    withTimeout(TIMEOUT) {
                        client.connect(SgeSettings("127.0.0.1", port, ByteArray(0), secure = false))
                    },
                )
                client.login("Example", TEST_PASSWORD)
                assertIs<SgeEvent.SgeLoginSucceededEvent>(withTimeout(TIMEOUT) { events.receive() })
                client.selectCharacter("Example")
                val event = withTimeout(TIMEOUT) { events.receive() }
                assertIs<SgeEvent.SgeErrorEvent>(event)
                assertEquals(SgeError.UNKNOWN_ERROR, event.errorCode)
            }
        }

    @Test
    fun manualLoginEmitsCompleteSalCredentials() =
        loginAndSelectCharacter(READY_RESPONSE) { event ->
            assertLaunchCredentials(event.credentials)
            assertFalse(
                event.credentials.salLines.any { TEST_PASSWORD in it },
                "Account password must not be present in SAL data",
            )
        }

    @Test
    fun autoConnectEmitsCompleteSalCredentials() =
        runBlocking {
            withClient({ line ->
                when {
                    line.startsWith("A\t") -> LOGIN_RESPONSE
                    line.startsWith("G\t") -> "G\tOK"
                    line.startsWith("C") -> "C\t0\t0\t0\t0\tCHARCODE\tExample"
                    line.startsWith("L\t") -> READY_RESPONSE
                    else -> null
                }
            }) { client, port, _, _ ->
                val result =
                    withTimeout(TIMEOUT) {
                        client.autoConnect(
                            SgeSettings("127.0.0.1", port, ByteArray(0), secure = false),
                            StoredConnection(
                                id = "1",
                                name = "Example",
                                username = "Example",
                                password = TEST_PASSWORD,
                                character = "Example",
                                code = "GS3",
                                proxySettings = ConnectionProxySettings.NONE,
                            ),
                        )
                    }
                val success = assertIs<AutoConnectResult.Success>(result)
                assertLaunchCredentials(success.credentials)
                assertFalse(
                    success.credentials.salLines.any { TEST_PASSWORD in it },
                    "Account password must not be present in SAL data",
                )
            }
        }

    @Test
    fun saturatedBlockingIoDoesNotDelaySgeLogin() =
        runBlocking {
            val proxy = JavaProxy(listOf("sh", "-c", "echo ready; exec sleep 60"))
            val ready = CompletableDeferred<Unit>()
            val reader = launch(Dispatchers.Default) { proxy.stdOut.collect { ready.complete(Unit) } }
            val entered = CountDownLatch(SharedDispatchers.IO_PARALLELISM - 1)
            val release = CountDownLatch(1)
            val blockers =
                List(SharedDispatchers.IO_PARALLELISM - 1) {
                    launch(SharedDispatchers.blockingIo) {
                        entered.countDown()
                        release.await()
                    }
                }
            try {
                withTimeout(TIMEOUT) { ready.await() }
                assertTrue(entered.await(10, TimeUnit.SECONDS), "blockingIo never saturated")
                withClient(
                    handler = { line -> if (line.startsWith("A\t")) LOGIN_RESPONSE else null },
                    dispatcher = SharedDispatchers.network,
                ) { client, port, events, _ ->
                    assertTrue(
                        withTimeout(TIMEOUT) {
                            client.connect(SgeSettings("127.0.0.1", port, ByteArray(0), secure = false))
                        },
                    )
                    client.login("Example", TEST_PASSWORD)
                    assertIs<SgeEvent.SgeLoginSucceededEvent>(withTimeout(TIMEOUT) { events.receive() })
                }
            } finally {
                release.countDown()
                proxy.close()
                blockers.forEach { it.cancel() }
                reader.cancel()
            }
        }

    @Test
    fun rejectsMissingGame() = rejectsMalformedResponse(READY_RESPONSE.replace("\tGAME=STORM", ""))

    @Test
    fun rejectsMissingGameCode() = rejectsMalformedResponse(READY_RESPONSE.replace("\tGAMECODE=GS3", ""))

    @Test
    fun rejectsMissingKey() = rejectsMalformedResponse(READY_RESPONSE.replace("\tKEY=$SESSION_KEY", ""))

    @Test
    fun rejectsInvalidPort() = rejectsMalformedResponse(READY_RESPONSE.replace("GAMEPORT=4900", "GAMEPORT=65536"))

    @Test
    fun rejectsInvalidOptionalProperty() = rejectsMalformedResponse("$READY_RESPONSE\tbad-name=value")

    @Test
    fun rejectsCarriageReturnBeforeResponseTerminator() = rejectsMalformedResponse("$READY_RESPONSE\r")

    @Test
    fun rejectsCarriageReturnInIdleResponse() =
        runBlocking {
            withClient(
                handler = { line ->
                    when {
                        line.startsWith("A\t") -> LOGIN_RESPONSE
                        line.startsWith("L\t") -> "$READY_RESPONSE\r"
                        else -> null
                    }
                },
                challengeTerminator = ByteArray(0),
                responseTerminator = "",
            ) { client, port, events, _ ->
                assertTrue(
                    withTimeout(TIMEOUT) {
                        client.connect(SgeSettings("127.0.0.1", port, ByteArray(0), secure = false))
                    },
                )
                client.login("Example", TEST_PASSWORD)
                assertIs<SgeEvent.SgeLoginSucceededEvent>(withTimeout(TIMEOUT) { events.receive() })
                client.selectCharacter("Example")
                val event = withTimeout(TIMEOUT) { events.receive() }
                assertIs<SgeEvent.SgeErrorEvent>(event)
                assertEquals(SgeError.UNKNOWN_ERROR, event.errorCode)
            }
        }

    @Test
    fun rejectsEveryMalformedResponseVariant() {
        for (response in malformedResponses) {
            rejectsMalformedResponse(response)
        }
    }

    @Test
    fun preservesEqualsInKey() =
        loginAndSelectCharacter(READY_RESPONSE.replace("KEY=$SESSION_KEY", "KEY=abc=def==")) { event ->
            assertEquals("abc=def==", event.credentials.key)
            assertTrue("KEY=abc=def==" in event.credentials.salLines)
        }

    @Test
    fun loginFailureDoesNotEmitCredentials() =
        runBlocking {
            withClient({ line ->
                if (line.startsWith("A\t")) "A\tExample\tPASSWORD" else null
            }) { client, port, events, _ ->
                assertTrue(
                    withTimeout(TIMEOUT) {
                        client.connect(SgeSettings("127.0.0.1", port, ByteArray(0), secure = false))
                    },
                )
                client.login("Example", TEST_PASSWORD)
                val event = withTimeout(TIMEOUT) { events.receive() }
                assertIs<SgeEvent.SgeErrorEvent>(event)
                assertEquals(SgeError.INVALID_PASSWORD, event.errorCode)
            }
        }

    @Test
    fun launchResponseDoesNotLeakSecretsToLogs() =
        runBlocking {
            val logs = Collections.synchronizedList(mutableListOf<LogEntry>())
            val savedWriters = Logger.config.logWriterList
            val savedSeverity = Logger.mutableConfig.minSeverity
            try {
                Logger.setLogWriters(recordingWriter(logs))
                Logger.setMinSeverity(Severity.Debug)
                withClient({ line ->
                    when {
                        line.startsWith("A\t") -> LOGIN_RESPONSE
                        line.startsWith("L\t") -> READY_RESPONSE
                        else -> null
                    }
                }) { client, port, events, _ ->
                    assertTrue(
                        withTimeout(TIMEOUT) {
                            client.connect(SgeSettings("127.0.0.1", port, ByteArray(0), secure = false))
                        },
                    )
                    client.login("Example", TEST_PASSWORD)
                    assertIs<SgeEvent.SgeLoginSucceededEvent>(withTimeout(TIMEOUT) { events.receive() })
                    client.selectCharacter("Example")
                    val event = withTimeout(TIMEOUT) { events.receive() }
                    assertIs<SgeEvent.SgeReadyToPlayEvent>(event)
                    assertLaunchCredentials(event.credentials)
                    assertFalse(event.credentials.salLines.any { TEST_PASSWORD in it })
                }
            } finally {
                Logger.mutableConfig.logWriterList = savedWriters
                Logger.mutableConfig.minSeverity = savedSeverity
            }
            val messages = capturedMessages(logs)
            assertNoSecretsInLogs(messages, SESSION_KEY, LOGIN_KEY, TEST_PASSWORD)
            assertTrue(
                messages.any { "SGE launch credentials validated" in it },
                "Expected debug log capture to record the validated launch",
            )
        }

    @Test
    fun malformedResponseDoesNotLeakSecretsToLogs() =
        runBlocking {
            val logs = Collections.synchronizedList(mutableListOf<LogEntry>())
            val savedWriters = Logger.config.logWriterList
            val savedSeverity = Logger.mutableConfig.minSeverity
            try {
                Logger.setLogWriters(recordingWriter(logs))
                Logger.setMinSeverity(Severity.Debug)
                withClient({ line ->
                    when {
                        line.startsWith("A\t") -> LOGIN_RESPONSE
                        line.startsWith("L\t") -> "$READY_RESPONSE\tbad-name=value"
                        else -> null
                    }
                }) { client, port, events, _ ->
                    assertTrue(
                        withTimeout(TIMEOUT) {
                            client.connect(SgeSettings("127.0.0.1", port, ByteArray(0), secure = false))
                        },
                    )
                    client.login("Example", TEST_PASSWORD)
                    assertIs<SgeEvent.SgeLoginSucceededEvent>(withTimeout(TIMEOUT) { events.receive() })
                    client.selectCharacter("Example")
                    val event = withTimeout(TIMEOUT) { events.receive() }
                    assertIs<SgeEvent.SgeErrorEvent>(event)
                    assertEquals(SgeError.UNKNOWN_ERROR, event.errorCode)
                }
            } finally {
                Logger.mutableConfig.logWriterList = savedWriters
                Logger.mutableConfig.minSeverity = savedSeverity
            }
            val messages = capturedMessages(logs)
            assertNoSecretsInLogs(messages, SESSION_KEY, LOGIN_KEY, TEST_PASSWORD)
            assertTrue(
                messages.any { "Invalid SGE launch properties" in it },
                "Expected debug log capture to record the invalid launch",
            )
        }

    @Test
    fun waitsForResponseTerminatorBeforeParsing() =
        runBlocking {
            val readChannel = ControlledReadChannel()
            withControlledClient(readChannel) { client, events ->
                val connect =
                    async {
                        client.connect(SgeSettings("127.0.0.1", 0, ByteArray(0), secure = false))
                    }
                readChannel.awaitReaderWaiting()
                assertFalse(connect.isCompleted)
                readChannel.deliver(ByteArray(32) + byteArrayOf('\n'.code.toByte()))
                assertTrue(withTimeout(TIMEOUT) { connect.await() })

                readChannel.awaitReaderWaiting()
                client.login("Example", TEST_PASSWORD)
                readChannel.deliver((LOGIN_RESPONSE + "\n").toByteArray(Charsets.ISO_8859_1))
                assertIs<SgeEvent.SgeLoginSucceededEvent>(withTimeout(TIMEOUT) { events.receive() })

                readChannel.awaitReaderWaiting()
                client.selectCharacter("Example")
                val splitIndex = READY_RESPONSE.indexOf("\tCHARACTER=Example")
                readChannel.deliver(
                    READY_RESPONSE.substring(0, splitIndex).toByteArray(Charsets.ISO_8859_1),
                )
                // The reader consumed the partial line and parked at the next read: it must not
                // parse or emit anything until the terminator arrives.
                readChannel.awaitReaderWaiting()
                assertNull(events.tryReceive().getOrNull())

                readChannel.deliver(
                    (READY_RESPONSE.substring(splitIndex) + "\n").toByteArray(Charsets.ISO_8859_1),
                )
                val event = withTimeout(TIMEOUT) { events.receive() }
                assertIs<SgeEvent.SgeReadyToPlayEvent>(event)
                assertLaunchCredentials(event.credentials)
            }
        }

    @Test
    fun readsResponsesThatArriveInPiecesWhole() =
        runBlocking {
            val readChannel = ControlledReadChannel()
            withControlledClient(readChannel) { client, events ->
                val connect =
                    async {
                        client.connect(SgeSettings("127.0.0.1", 0, ByteArray(0), secure = false))
                    }
                readChannel.awaitReaderWaiting()
                assertFalse(connect.isCompleted)
                readChannel.deliver(ByteArray(32))
                assertTrue(withTimeout(TIMEOUT) { connect.await() })
                // The challenge is consumed exactly, so the reader parks waiting for a response.
                readChannel.awaitReaderWaiting()
                assertNull(events.tryReceive().getOrNull())

                client.login("Example", TEST_PASSWORD)
                val loginSplit = LOGIN_RESPONSE.indexOf("\tOK")
                readChannel.deliver(
                    LOGIN_RESPONSE.substring(0, loginSplit).toByteArray(Charsets.ISO_8859_1),
                )
                readChannel.awaitReaderWaiting()
                readChannel.deliver(
                    LOGIN_RESPONSE.substring(loginSplit).toByteArray(Charsets.ISO_8859_1),
                )
                assertIs<SgeEvent.SgeLoginSucceededEvent>(withTimeout(TIMEOUT) { events.receive() })

                client.selectCharacter("Example")
                val splitIndex = READY_RESPONSE.indexOf("\tCHARACTER=Example")
                readChannel.deliver(
                    READY_RESPONSE.substring(0, splitIndex).toByteArray(Charsets.ISO_8859_1),
                )
                readChannel.awaitReaderWaiting()
                readChannel.deliver(
                    READY_RESPONSE.substring(splitIndex).toByteArray(Charsets.ISO_8859_1),
                )
                val event = withTimeout(TIMEOUT) { events.receive() }
                assertIs<SgeEvent.SgeReadyToPlayEvent>(event)
                assertLaunchCredentials(event.credentials)
            }
        }

    @Test
    fun rejectsLaunchFieldWithoutEqualsAndClosesConnection() =
        runBlocking {
            val malformed = READY_RESPONSE.replace("GAMEPORT=4900", "GAMEPORT")
            withClient(
                handler = { line ->
                    when {
                        line.startsWith("A\t") -> LOGIN_RESPONSE
                        line.startsWith("L\t") -> malformed
                        else -> null
                    }
                },
            ) { client, port, events, server ->
                assertTrue(
                    withTimeout(TIMEOUT) {
                        client.connect(SgeSettings("127.0.0.1", port, ByteArray(0), secure = false))
                    },
                )
                client.login("Example", TEST_PASSWORD)
                assertIs<SgeEvent.SgeLoginSucceededEvent>(withTimeout(TIMEOUT) { events.receive() })
                client.selectCharacter("Example")
                val event = withTimeout(TIMEOUT) { events.receive() }
                assertIs<SgeEvent.SgeErrorEvent>(event)
                assertEquals(SgeError.UNKNOWN_ERROR, event.errorCode)
                server.awaitPeerClosed()
            }
        }

    @Test
    fun readsChallengeTerminatorSplitAcrossReads() =
        runBlocking {
            val readChannel = ControlledReadChannel()
            withControlledClient(readChannel) { client, events ->
                val connect =
                    async {
                        client.connect(SgeSettings("127.0.0.1", 0, ByteArray(0), secure = false))
                    }
                readChannel.awaitReaderWaiting()
                assertFalse(connect.isCompleted)
                readChannel.deliver(ByteArray(32))
                // Parked waiting for the terminator: connect must not complete on a partial
                // challenge.
                readChannel.awaitReaderWaiting()
                assertFalse(connect.isCompleted)
                readChannel.deliver(byteArrayOf('\n'.code.toByte()))
                assertTrue(withTimeout(TIMEOUT) { connect.await() })
                // The terminator was consumed, so the response reader starts on a clean line and
                // waits for server data rather than seeing an empty line.
                readChannel.awaitReaderWaiting()
                assertNull(events.tryReceive().getOrNull())
            }
        }

    @Test
    fun readsCrlfChallengeTerminatorSplitAcrossReads() =
        runBlocking {
            val readChannel = ControlledReadChannel()
            withControlledClient(readChannel) { client, events ->
                val connect =
                    async {
                        client.connect(SgeSettings("127.0.0.1", 0, ByteArray(0), secure = false))
                    }
                readChannel.awaitReaderWaiting()
                readChannel.deliver(ByteArray(32) + byteArrayOf('\r'.code.toByte()))
                readChannel.awaitReaderWaiting()
                assertFalse(connect.isCompleted)
                readChannel.deliver(byteArrayOf('\n'.code.toByte()))
                assertTrue(withTimeout(TIMEOUT) { connect.await() })
                readChannel.awaitReaderWaiting()
                assertNull(events.tryReceive().getOrNull())

                client.login("Example", TEST_PASSWORD)
                readChannel.deliver((LOGIN_RESPONSE + "\n").toByteArray(Charsets.ISO_8859_1))
                assertIs<SgeEvent.SgeLoginSucceededEvent>(withTimeout(TIMEOUT) { events.receive() })
            }
        }

    @Test
    fun closesConnectionWhenChallengeTerminatorIsRejected() =
        runBlocking {
            withClient(
                handler = { null },
                challengeTerminator = byteArrayOf('X'.code.toByte()),
            ) { client, port, events, server ->
                assertFalse(
                    withTimeout(TIMEOUT) {
                        client.connect(SgeSettings("127.0.0.1", port, ByteArray(0), secure = false))
                    },
                )
                // The client is still open; only closing the socket on handshake failure lets the
                // peer observe EOF before fixture teardown.
                server.awaitPeerClosed()
                assertNull(events.tryReceive().getOrNull())
            }
        }

    @Test
    fun closesConnectionWhenCrlfChallengeTerminatorIsMalformed() =
        runBlocking {
            withClient(
                handler = { null },
                challengeTerminator = byteArrayOf('\r'.code.toByte(), 'X'.code.toByte()),
            ) { client, port, events, server ->
                assertFalse(
                    withTimeout(TIMEOUT) {
                        client.connect(SgeSettings("127.0.0.1", port, ByteArray(0), secure = false))
                    },
                )
                server.awaitPeerClosed()
                assertNull(events.tryReceive().getOrNull())
            }
        }

    @Test
    fun closesPeerBeforeResponseTerminatorFailsLogin() =
        runBlocking {
            withClient(
                handler = { line ->
                    when {
                        line.startsWith("A\t") -> LOGIN_RESPONSE
                        line.startsWith("L\t") -> READY_RESPONSE
                        else -> null
                    }
                },
                writeResponse = { output, response ->
                    if (response == READY_RESPONSE) {
                        output.write(response.toByteArray(Charsets.ISO_8859_1))
                        output.flush()
                        output.close()
                    } else {
                        output.write((response + "\n").toByteArray(Charsets.ISO_8859_1))
                        output.flush()
                    }
                },
            ) { client, port, events, _ ->
                assertTrue(
                    withTimeout(TIMEOUT) {
                        client.connect(SgeSettings("127.0.0.1", port, ByteArray(0), secure = false))
                    },
                )
                client.login("Example", TEST_PASSWORD)
                assertIs<SgeEvent.SgeLoginSucceededEvent>(withTimeout(TIMEOUT) { events.receive() })
                client.selectCharacter("Example")
                val event = withTimeout(TIMEOUT) { events.receive() }
                assertIs<SgeEvent.SgeErrorEvent>(event)
                assertEquals(SgeError.UNKNOWN_ERROR, event.errorCode)
            }
        }

    @Test
    fun readsChallengeSplitAcrossReads() =
        runBlocking {
            val readChannel = ControlledReadChannel()
            withControlledClient(readChannel) { client, events ->
                val connect =
                    async {
                        client.connect(SgeSettings("127.0.0.1", 0, ByteArray(0), secure = false))
                    }
                readChannel.awaitReaderWaiting()
                assertFalse(connect.isCompleted)
                readChannel.deliver(ByteArray(20))
                // Parked waiting for the rest of the challenge: connect must not complete on a
                // partial challenge.
                readChannel.awaitReaderWaiting()
                assertFalse(connect.isCompleted)
                readChannel.deliver(ByteArray(12))
                assertTrue(withTimeout(TIMEOUT) { connect.await() })
                // The challenge was consumed exactly, so the response reader starts clean and
                // waits for server data.
                readChannel.awaitReaderWaiting()
                assertNull(events.tryReceive().getOrNull())
            }
        }

    private fun rejectsTruncatedLaunchResponse(terminate: ControlledReadChannel.() -> Unit) =
        runBlocking {
            val readChannel = ControlledReadChannel()
            withControlledClient(readChannel) { client, events ->
                val connect =
                    async {
                        client.connect(SgeSettings("127.0.0.1", 0, ByteArray(0), secure = false))
                    }
                readChannel.awaitReaderWaiting()
                readChannel.deliver(ByteArray(32))
                assertTrue(withTimeout(TIMEOUT) { connect.await() })
                readChannel.awaitReaderWaiting()

                client.login("Example", TEST_PASSWORD)
                readChannel.deliver(LOGIN_RESPONSE.toByteArray(Charsets.ISO_8859_1))
                assertIs<SgeEvent.SgeLoginSucceededEvent>(withTimeout(TIMEOUT) { events.receive() })
                readChannel.awaitReaderWaiting()

                client.selectCharacter("Example")
                // A valid-looking prefix with every required field, but the rest is still in transit.
                val prefix = READY_RESPONSE.substringBefore("\tCHARACTER=Example")
                readChannel.deliver(prefix.toByteArray(Charsets.ISO_8859_1))
                readChannel.awaitReaderWaiting()
                readChannel.terminate()

                val event = withTimeout(TIMEOUT) { events.receive() }
                assertIs<SgeEvent.SgeErrorEvent>(event)
                assertEquals(SgeError.UNKNOWN_ERROR, event.errorCode)
                assertNull(events.tryReceive().getOrNull(), "a truncated response must not launch")
            }
        }

    @Test
    fun anInterruptedLaunchResponseIsRejected() = rejectsTruncatedLaunchResponse { fail(IOException("connection reset")) }

    @Test
    fun anOrderlyClosedLaunchResponseIsRejected() = rejectsTruncatedLaunchResponse { cancel(null) }

    @Test
    fun closesConnectionWhenTheChallengeEndsEarly() =
        runBlocking {
            val readChannel = ControlledReadChannel()
            withControlledClient(readChannel) { client, events ->
                val connect =
                    async {
                        client.connect(SgeSettings("127.0.0.1", 0, ByteArray(0), secure = false))
                    }
                readChannel.awaitReaderWaiting()
                readChannel.deliver(ByteArray(10))
                readChannel.awaitReaderWaiting()
                readChannel.cancel(null)
                assertFalse(withTimeout(TIMEOUT) { connect.await() })
                assertNull(events.tryReceive().getOrNull())
            }
        }
}

private class LogEntry(
    val message: String,
    val throwable: Throwable?,
)

private fun recordingWriter(logs: MutableList<LogEntry>): LogWriter =
    object : LogWriter() {
        override fun log(
            severity: Severity,
            message: String,
            tag: String,
            throwable: Throwable?,
        ) {
            logs += LogEntry(message, throwable)
        }
    }

private fun capturedMessages(logs: MutableList<LogEntry>): List<String> =
    synchronized(logs) {
        logs.map { entry ->
            entry.message + (entry.throwable?.let { "\n" + it.stackTraceToString() } ?: "")
        }
    }

private fun assertNoSecretsInLogs(
    messages: List<String>,
    sessionKey: String,
    loginKey: String,
    password: String,
) {
    assertTrue(
        messages.isNotEmpty(),
        "Expected debug log capture to be active",
    )

    assertFalse(
        messages.any { sessionKey in it },
        "SGE session key appeared in log output",
    )

    assertFalse(
        messages.any { loginKey in it },
        "SGE login key appeared in log output",
    )

    assertFalse(
        messages.any { password in it },
        "Account password appeared in log output",
    )
}

private suspend fun CoroutineScope.withClient(
    handler: (String) -> String?,
    writeResponse: ((OutputStream, String) -> Unit)? = null,
    challengeTerminator: ByteArray = byteArrayOf('\n'.code.toByte()),
    responseTerminator: String = "\n",
    dispatcher: CoroutineDispatcher = Dispatchers.IO,
    block: suspend (
        client: SgeClientImpl,
        port: Int,
        events: ReceiveChannel<SgeEvent>,
        server: FakeSgeServer,
    ) -> Unit,
) {
    FakeSgeServer(handler, writeResponse, challengeTerminator, responseTerminator).use { server ->
        val client = SgeClientImpl(dispatcher)
        val events = Channel<SgeEvent>(Channel.UNLIMITED)
        val collector =
            launch(start = CoroutineStart.UNDISPATCHED) {
                client.eventFlow.collect { events.send(it) }
            }
        try {
            block(client, server.port, events, server)
        } finally {
            client.close()
            collector.cancelAndJoin()
        }
        assertNull(server.failureOrNull(), "the fake SGE server failed")
    }
}

private suspend fun CoroutineScope.withControlledClient(
    readChannel: ControlledReadChannel,
    block: suspend (client: SgeClientImpl, events: ReceiveChannel<SgeEvent>) -> Unit,
) {
    val client = SgeClientImpl(Dispatchers.IO)
    val writeChannel = ByteChannel()
    client.connectionFactoryForTest = {
        SocketConnection(
            readChannel = readChannel,
            writeChannel = writeChannel,
            close = {
                readChannel.cancel(null)
                writeChannel.cancel(null)
            },
        )
    }
    val events = Channel<SgeEvent>(Channel.UNLIMITED)
    val collector =
        launch(start = CoroutineStart.UNDISPATCHED) {
            client.eventFlow.collect { events.send(it) }
        }
    try {
        block(client, events)
    } finally {
        client.close()
        collector.cancelAndJoin()
    }
}

/**
 * A server-to-client stream whose read boundaries are chosen by the test. [awaitReaderWaiting]
 * returns only once the client has consumed every delivered byte and is parked waiting for more,
 * making fragmentation tests independent of socket packet coalescing.
 */
@OptIn(InternalAPI::class)
private class ControlledReadChannel : ByteReadChannel {
    private val buffer = Buffer()
    private val lock = Any()
    private val fragments = Channel<ByteArray>(Channel.UNLIMITED)
    private var currentGeneration = 0L
    private val parkedGeneration = MutableStateFlow(-1L)
    private var closed = false
    private var failure: Throwable? = null

    override val closedCause: Throwable? get() = failure
    override val isClosedForRead: Boolean get() = closed || failure != null
    override val readBuffer: Source get() = buffer

    override suspend fun awaitContent(min: Int): Boolean {
        if (!buffer.exhausted()) {
            failure?.let { throw it }
            return true
        }
        val gen =
            synchronized(lock) {
                failure?.let { throw it }
                if (closed) return false
                val ready = fragments.tryReceive()
                if (ready.isSuccess) {
                    val bytes = ready.getOrThrow()
                    buffer.write(bytes, 0, bytes.size)
                    return true
                }
                if (ready.isClosed) {
                    closed = true
                    return false
                }
                currentGeneration
            }
        parkedGeneration.value = gen
        val next =
            try {
                fragments.receiveCatching()
            } finally {
                parkedGeneration.value = -1L
            }
        failure?.let { throw it }
        if (next.isClosed) {
            closed = true
            return false
        }
        val bytes = next.getOrThrow()
        buffer.write(bytes, 0, bytes.size)
        return true
    }

    override fun cancel(cause: Throwable?) {
        synchronized(lock) {
            closed = true
            fragments.close()
        }
    }

    fun deliver(bytes: ByteArray) {
        synchronized(lock) {
            currentGeneration++
            check(fragments.trySend(bytes).isSuccess) { "Controlled read channel is closed" }
        }
    }

    fun fail(cause: Throwable) {
        synchronized(lock) {
            failure = cause
            fragments.close()
        }
    }

    suspend fun awaitReaderWaiting() {
        val targetGen = synchronized(lock) { currentGeneration }
        withTimeout(TIMEOUT) { parkedGeneration.first { it == targetGen } }
    }
}

private class FakeSgeServer(
    private val handler: (String) -> String?,
    private val writeResponse: ((OutputStream, String) -> Unit)? = null,
    private val challengeTerminator: ByteArray = byteArrayOf('\n'.code.toByte()),
    private val responseTerminator: String = "\n",
) : AutoCloseable {
    private val server = ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"))
    val port: Int = server.localPort
    private val failure = AtomicReference<Throwable?>(null)
    private val peerClosed = CompletableDeferred<Unit>()

    @Volatile
    private var clientSocket: Socket? = null

    suspend fun awaitPeerClosed() {
        withTimeout(TIMEOUT) { peerClosed.await() }
    }

    private val thread =
        thread(isDaemon = true, name = "FakeSgeServer") {
            try {
                server.accept().use { socket ->
                    clientSocket = socket
                    val input = socket.getInputStream()
                    val output = socket.getOutputStream()
                    // The client asks for the password hash with a K request.
                    readLine(input) ?: return@use
                    output.write(ByteArray(32) + challengeTerminator)
                    output.flush()
                    while (true) {
                        val line = readLine(input)
                        if (line == null) {
                            peerClosed.complete(Unit)
                            break
                        }
                        val response = handler(line) ?: break
                        if (writeResponse != null) {
                            writeResponse(output, response)
                        } else {
                            output.write((response + responseTerminator).toByteArray(Charsets.ISO_8859_1))
                            output.flush()
                        }
                    }
                }
            } catch (_: IOException) {
                // The client hung up during teardown.
            } catch (t: Throwable) {
                failure.set(t)
            }
        }

    fun failureOrNull(): Throwable? = failure.get()

    private fun readLine(input: InputStream): String? {
        val bytes = ByteArrayOutputStream()
        while (true) {
            val next = input.read()
            if (next == -1) return if (bytes.size() == 0) null else bytes.toString(Charsets.ISO_8859_1)
            if (next == '\n'.code) return bytes.toString(Charsets.ISO_8859_1).removeSuffix("\r")
            bytes.write(next)
        }
    }

    override fun close() {
        runCatching { clientSocket?.close() }
        runCatching { server.close() }
        thread.join(2000)
    }
}
