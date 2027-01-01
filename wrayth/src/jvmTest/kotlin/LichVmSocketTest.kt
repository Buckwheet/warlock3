import io.ktor.client.HttpClient
import io.ktor.client.HttpClientConfig
import io.ktor.client.engine.cio.CIO
import io.ktor.client.engine.cio.CIOEngineConfig
import io.ktor.client.plugins.logging.LogLevel
import io.ktor.client.plugins.logging.Logger
import io.ktor.client.plugins.logging.Logging
import io.ktor.client.plugins.websocket.WebSockets
import io.ktor.client.request.HttpSendPipeline
import io.ktor.client.request.get
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpHeaders
import io.ktor.server.application.install
import io.ktor.server.engine.embeddedServer
import io.ktor.server.response.respondRedirect
import io.ktor.server.response.respondText
import io.ktor.server.routing.get
import io.ktor.server.routing.routing
import io.ktor.server.websocket.DefaultWebSocketServerSession
import io.ktor.server.websocket.webSocket
import io.ktor.websocket.Frame
import io.ktor.websocket.close
import io.ktor.websocket.readText
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.io.IOException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import warlockfe.warlock3.core.lichvm.LichVmCharacter
import warlockfe.warlock3.core.lichvm.LichVmControl
import warlockfe.warlock3.core.lichvm.LichVmLogFileWriter
import warlockfe.warlock3.core.lichvm.LichVmStartRequest
import warlockfe.warlock3.wrayth.network.LichVmException
import warlockfe.warlock3.wrayth.network.LichVmSocket
import warlockfe.warlock3.wrayth.network.LichVmStopResult
import warlockfe.warlock3.wrayth.network.RedactionSecrets
import warlockfe.warlock3.wrayth.network.stripCommandPrefix
import java.io.InputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.nio.file.Files
import java.util.Base64
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicInteger
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.EmptyCoroutineContext
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue
import io.ktor.server.cio.CIO as ServerCIO
import io.ktor.server.websocket.WebSockets as ServerWebSockets

// The Lich MicroVM transport, against a real WebSocket server that stands in for the agent. The
// wire protocol is text control frames plus channel-tagged binary frames; game bytes are one
// continuous windows-1252 stream and log bytes never reach it.
class LichVmSocketTest {
    @Test
    fun authenticatesAndWaitsForStarted() {
        val authorization = CompletableDeferred<String?>()
        val startFrame = CompletableDeferred<Frame>()
        val logReceived = CompletableDeferred<String>()
        val allowStarted = CompletableDeferred<Unit>()
        val stopFrame = CompletableDeferred<Frame>()

        withAgent(
            handler = {
                authorization.complete(call.request.headers[HttpHeaders.Authorization])

                startFrame.complete(incoming.receive())

                send(
                    Frame.Binary(
                        fin = true,
                        data = byteArrayOf(1) + "Starting Lich".encodeToByteArray(),
                    ),
                )

                allowStarted.await()

                send(Frame.Text("""{"type":"started","request_id":"request-1"}"""))

                stopFrame.complete(incoming.receive())
            },
        ) { client, scope, wsUrl ->
            withTimeout(AWAIT_TIMEOUT_MILLIS) {
                coroutineScope {
                    val connecting =
                        async {
                            connect(
                                client = client,
                                scope = scope,
                                wsUrl = wsUrl,
                                onLog = { logReceived.complete(it) },
                            )
                        }

                    assertEquals("Bearer test-session-token", authorization.await())

                    val start = assertIs<Frame.Text>(startFrame.await())
                    val json = Json.parseToJsonElement(start.readText()).jsonObject
                    assertEquals("start", json.getValue("type").jsonPrimitive.content)
                    assertEquals("request-1", json.getValue("request_id").jsonPrimitive.content)

                    assertEquals("Starting Lich", logReceived.await())

                    // Negative control: a log frame is not a startup ACK.
                    assertFalse(connecting.isCompleted)

                    allowStarted.complete(Unit)

                    val socket = connecting.await()
                    socket.close()
                    stopFrame.await()
                    assertTrue(socket.isClosed)
                }
            }
        }
    }

    @Test
    fun logFileControlFrameIsForwardedToCallback() {
        val received = CompletableDeferred<LichVmControl.LogFile>()
        withAgent(
            handler = {
                incoming.receive()
                send(Frame.Text("""{"type":"started","request_id":"request-1"}"""))
                send(
                    Frame.Text(
                        """{"type":"log_file","character":0,"path":"GS3-Aether/2026/12/a.xml","data_b64":"aGVsbG8="}""",
                    ),
                )
            },
        ) { client, scope, wsUrl ->
            withTimeout(AWAIT_TIMEOUT_MILLIS) {
                val socket =
                    connect(
                        client = client,
                        scope = scope,
                        wsUrl = wsUrl,
                        onLogFile = { received.complete(it) },
                    )
                val file = received.await()
                assertEquals(0, file.character)
                assertEquals("GS3-Aether/2026/12/a.xml", file.path)
                assertEquals("aGVsbG8=", file.dataB64)
                socket.close()
            }
        }
    }

    @Test
    fun logFileCallbackFailureDoesNotCloseSocket() {
        val logged = CompletableDeferred<Unit>()
        val serverDone = CompletableDeferred<Unit>()
        withAgent(
            handler = {
                incoming.receive()
                send(Frame.Text("""{"type":"started","request_id":"request-1"}"""))
                send(
                    Frame.Text(
                        """{"type":"log_file","character":0,"path":"GS3-Aether/2026/12/a.xml","data_b64":"aGVsbG8="}""",
                    ),
                )
                send(Frame.Binary(fin = true, data = byteArrayOf(0) + "ok\n".encodeToByteArray()))
                serverDone.complete(Unit)
                incoming.receive()
            },
        ) { client, scope, wsUrl ->
            withTimeout(AWAIT_TIMEOUT_MILLIS) {
                val socket =
                    connect(
                        client = client,
                        scope = scope,
                        wsUrl = wsUrl,
                        onLogFile = {
                            logged.complete(Unit)
                            error("disk failure")
                        },
                    )
                logged.await()
                assertEquals("ok", socket.readLine())
                serverDone.await()
                socket.close()
            }
        }
    }

    @Test
    fun pendingLogFileWriteDoesNotBlockStoppedAcknowledgement() {
        val writeStarted = CompletableDeferred<Unit>()
        val releaseWrite = CompletableDeferred<Unit>()
        val stoppedOutcome = CompletableDeferred<LichVmStopResult>()

        withAgent(
            handler = {
                incoming.receive()
                send(Frame.Text("""{"type":"started","request_id":"request-1"}"""))
                send(
                    Frame.Text(
                        """{"type":"log_file","character":0,"path":"GS3-Aether/2026/12/a.xml","data_b64":"aGVsbG8="}""",
                    ),
                )
                val stop = assertIs<Frame.Text>(incoming.receive())
                val stopJson = Json.parseToJsonElement(stop.readText()).jsonObject
                assertEquals("stop", stopJson.getValue("type").jsonPrimitive.content)
                val stopRequestId = stopJson.getValue("request_id").jsonPrimitive.content
                send(Frame.Text("""{"type":"stopped","request_id":"$stopRequestId"}"""))
                for (frame in incoming) {
                    // Wait for the client to close after capturing the acknowledgement.
                }
            },
        ) { client, scope, wsUrl ->
            withTimeout(AWAIT_TIMEOUT_MILLIS) {
                val socket =
                    connect(
                        client = client,
                        scope = scope,
                        wsUrl = wsUrl,
                        onLogFile = {
                            writeStarted.complete(Unit)
                            releaseWrite.await()
                        },
                        onStopped = { stoppedOutcome.complete(it) },
                        stopAckTimeoutMillis = AWAIT_TIMEOUT_MILLIS,
                    )
                try {
                    withTimeout(AWAIT_TIMEOUT_MILLIS) { writeStarted.await() }
                    socket.close()
                    val outcome =
                        assertIs<LichVmStopResult.Stopped>(
                            withTimeout(AWAIT_TIMEOUT_MILLIS) { stoppedOutcome.await() },
                        )
                    assertEquals("request-1", outcome.requestId)
                    assertTrue(outcome.cleanShutdown)
                } finally {
                    releaseWrite.complete(Unit)
                    socket.close()
                }
            }
        }
    }

    @Test
    fun queuedLogChunksDrainAfterStoppedAcknowledgement() {
        val directory = Files.createTempDirectory("lichvm-log-drain-test")
        val relative = "GS3-Aether/2026/12/2026-12-22_06-15-00.xml"
        val firstBytes = "<log>first</log>".encodeToByteArray()
        val secondBytes = "<log>final</log>".encodeToByteArray()
        val firstEncoding = Base64.getEncoder().encodeToString(firstBytes)
        val secondEncoding = Base64.getEncoder().encodeToString(secondBytes)
        val firstWriteStarted = CompletableDeferred<Unit>()
        val releaseFirstWrite = CompletableDeferred<Unit>()
        val stoppedOutcome = CompletableDeferred<LichVmStopResult>()

        try {
            val writer = LichVmLogFileWriter(Dispatchers.IO)
            withAgent(
                handler = {
                    incoming.receive()
                    send(Frame.Text("""{"type":"started","request_id":"request-1"}"""))
                    send(
                        Frame.Text(
                            """{"type":"log_file","character":0,"path":"$relative","data_b64":"$firstEncoding"}""",
                        ),
                    )
                    val stop = assertIs<Frame.Text>(incoming.receive())
                    val stopRequestId =
                        Json
                            .parseToJsonElement(stop.readText())
                            .jsonObject
                            .getValue("request_id")
                            .jsonPrimitive
                            .content
                    // A final chunk sent after the client began closing, just before `stopped`,
                    // must still be accepted and written.
                    send(
                        Frame.Text(
                            """{"type":"log_file","character":0,"path":"$relative","data_b64":"$secondEncoding"}""",
                        ),
                    )
                    send(Frame.Text("""{"type":"stopped","request_id":"$stopRequestId"}"""))
                    for (frame in incoming) {
                        // Wait for the client to close after draining the queued chunks.
                    }
                },
            ) { client, scope, wsUrl ->
                withTimeout(AWAIT_TIMEOUT_MILLIS) {
                    val socket =
                        connect(
                            client = client,
                            scope = scope,
                            wsUrl = wsUrl,
                            onLogFile = { logFile ->
                                if (logFile.dataB64 == firstEncoding) {
                                    firstWriteStarted.complete(Unit)
                                    releaseFirstWrite.await()
                                }
                                writer.write(directory.toString(), logFile.path, logFile.dataB64)
                            },
                            onStopped = { stoppedOutcome.complete(it) },
                            stopAckTimeoutMillis = AWAIT_TIMEOUT_MILLIS,
                        )
                    try {
                        withTimeout(AWAIT_TIMEOUT_MILLIS) { firstWriteStarted.await() }
                        val closing = async { socket.closeAndAwait() }
                        assertIs<LichVmStopResult.Stopped>(
                            withTimeout(AWAIT_TIMEOUT_MILLIS) { stoppedOutcome.await() },
                        )
                        releaseFirstWrite.complete(Unit)
                        withTimeout(AWAIT_TIMEOUT_MILLIS) { closing.await() }
                        assertContentEquals(
                            firstBytes + secondBytes,
                            Files.readAllBytes(directory.resolve(relative)),
                        )
                    } finally {
                        releaseFirstWrite.complete(Unit)
                        socket.close()
                    }
                }
            }
        } finally {
            directory.toFile().deleteRecursively()
        }
    }

    @Test
    fun startupErrorSurfacesAgentMessage() {
        withAgent(
            handler = {
                incoming.receive()
                send(Frame.Text("""{"type":"error","message":"Invalid SAL"}"""))
            },
        ) { client, scope, wsUrl ->
            withTimeout(AWAIT_TIMEOUT_MILLIS) {
                val failure =
                    assertFailsWith<LichVmException> {
                        connect(client, scope, wsUrl)
                    }
                assertEquals("Invalid SAL", failure.message)
            }
        }
    }

    @Test
    fun startupErrorRedactsKnownCredentials() {
        val request =
            startRequest(key = "sal-secret-value")
        val sessionToken = "session-secret-token"

        withAgent(
            handler = {
                incoming.receive()
                send(
                    Frame.Text(
                        """{"type":"error","message":"bad KEY=other-secret Bearer other-token raw session-secret-token sal-secret-value"}""",
                    ),
                )
            },
        ) { client, scope, wsUrl ->
            withTimeout(AWAIT_TIMEOUT_MILLIS) {
                val failure =
                    assertFailsWith<LichVmException> {
                        connect(
                            client = client,
                            scope = scope,
                            wsUrl = wsUrl,
                            sessionToken = sessionToken,
                            request = request,
                        )
                    }
                val message = failure.message.orEmpty()
                assertFalse(message.contains(sessionToken), "session token leaked: $message")
                assertFalse(message.contains("sal-secret-value"), "SAL key leaked: $message")
                assertFalse(message.contains("other-secret"), "KEY value leaked: $message")
                assertFalse(message.contains("other-token"), "Bearer value leaked: $message")
                assertTrue(message.contains("[REDACTED]"), "no redaction marker in: $message")
            }
        }
    }

    @Test
    fun startupErrorRedactsUploadPayloads() {
        val scriptsPayload = "scripts-upload-payload-sentinel"
        val databasePayload = "database-upload-payload-sentinel"
        val request =
            startRequest(
                scripts = scriptsPayload,
                database = databasePayload,
            )

        withAgent(
            handler = {
                incoming.receive()
                send(
                    Frame.Text(
                        """{"type":"error","message":"bad upload scripts=$scriptsPayload database=$databasePayload"}""",
                    ),
                )
            },
        ) { client, scope, wsUrl ->
            withTimeout(AWAIT_TIMEOUT_MILLIS) {
                val failure =
                    assertFailsWith<LichVmException> {
                        connect(
                            client = client,
                            scope = scope,
                            wsUrl = wsUrl,
                            request = request,
                        )
                    }
                val message = failure.message.orEmpty()
                assertFalse(message.contains(scriptsPayload), "scripts payload leaked: $message")
                assertFalse(message.contains(databasePayload), "database payload leaked: $message")
                assertTrue(message.contains("[REDACTED]"), "no redaction marker in: $message")
            }
        }
    }

    @Test
    fun logFramesRedactUploadPayloads() {
        val scriptsPayload = "scripts-log-payload-sentinel"
        val databasePayload = "database-log-payload-sentinel"
        val request =
            startRequest(
                scripts = scriptsPayload,
                database = databasePayload,
            )
        val logReceived = CompletableDeferred<String>()

        withAgent(
            handler = {
                incoming.receive()
                send(
                    Frame.Binary(
                        fin = true,
                        data =
                            byteArrayOf(1) +
                                "agent log scripts=$scriptsPayload database=$databasePayload".encodeToByteArray(),
                    ),
                )
                send(Frame.Text("""{"type":"started"}"""))
            },
        ) { client, scope, wsUrl ->
            withTimeout(AWAIT_TIMEOUT_MILLIS) {
                val socket =
                    connect(
                        client = client,
                        scope = scope,
                        wsUrl = wsUrl,
                        request = request,
                        onLog = { logReceived.complete(it) },
                    )
                try {
                    val log = logReceived.await()
                    assertFalse(log.contains(scriptsPayload), "scripts payload leaked: $log")
                    assertFalse(log.contains(databasePayload), "database payload leaked: $log")
                    assertTrue(log.contains("[REDACTED]"), "no redaction marker in: $log")
                } finally {
                    socket.close()
                }
            }
        }
    }

    @Test
    fun postStartupDiagnosticsStillRedactReleasedUploadPayloads() {
        val scriptsPayload = "c2NyaXB0cy1yZWxlYXNlZC1wYXlsb2FkLXNlbnRpbmVsLTAxMjM0NTY3ODk="
        val databasePayload = "ZGF0YWJhc2UtcmVsZWFzZWQtcGF5bG9hZC1zZW50aW5lbC0wMTIzNDU2Nzg5"
        val request = startRequest(scripts = scriptsPayload, database = databasePayload)
        val logReceived = CompletableDeferred<String>()
        val release = CompletableDeferred<Unit>()

        withAgent(
            handler = {
                incoming.receive()
                send(Frame.Text("""{"type":"started"}"""))
                send(
                    Frame.Binary(
                        fin = true,
                        data =
                            byteArrayOf(1) +
                                "post-startup log scripts=$scriptsPayload database=$databasePayload".encodeToByteArray(),
                    ),
                )
                send(
                    Frame.Text(
                        """{"type":"error","message":"post-startup error scripts=$scriptsPayload database=$databasePayload"}""",
                    ),
                )
                release.await()
            },
        ) { client, scope, wsUrl ->
            withTimeout(AWAIT_TIMEOUT_MILLIS) {
                val socket =
                    connect(
                        client = client,
                        scope = scope,
                        wsUrl = wsUrl,
                        request = request,
                        onLog = { logReceived.complete(it) },
                    )
                try {
                    val log = logReceived.await()
                    assertFalse(log.contains(scriptsPayload), "scripts payload leaked: $log")
                    assertFalse(log.contains(databasePayload), "database payload leaked: $log")
                    assertTrue(log.contains("[REDACTED]"), "no redaction marker in: $log")

                    val failure = assertFailsWith<IOException> { socket.readLine() }
                    val message = failure.message.orEmpty()
                    assertFalse(message.contains(scriptsPayload), "scripts payload leaked: $message")
                    assertFalse(message.contains(databasePayload), "database payload leaked: $message")
                    assertTrue(message.contains("[REDACTED]"), "no redaction marker in: $message")
                } finally {
                    release.complete(Unit)
                    socket.close()
                }
            }
        }
    }

    @Test
    fun redactionSecretsRedactUploadPayloadsWithoutRetainingThem() {
        val scriptsPayload = "c2NyaXB0cy1yZWxlYXNlZC1wYXlsb2FkLXNlbnRpbmVsLTAxMjM0NTY3ODk="
        val databasePayload = "ZGF0YWJhc2UtcmVsZWFzZWQtcGF5bG9hZC1zZW50aW5lbC0wMTIzNDU2Nzg5"
        val redactor =
            RedactionSecrets(
                listOf("session-secret"),
                scriptsPayload,
                databasePayload,
            )

        for (field in RedactionSecrets::class.java.declaredFields) {
            field.isAccessible = true
            val value = field.get(redactor).toString()
            assertFalse(value.contains(scriptsPayload), "scripts payload retained by ${field.name}")
            assertFalse(value.contains(databasePayload), "database payload retained by ${field.name}")
        }

        val result = redactor.redact("scripts=$scriptsPayload database=$databasePayload session=session-secret")
        assertFalse(result.contains(scriptsPayload), "scripts payload leaked: $result")
        assertFalse(result.contains(databasePayload), "database payload leaked: $result")
        assertFalse(result.contains("session-secret"), "fixed secret leaked: $result")
        assertTrue(result.contains("[REDACTED]"), "no redaction marker in: $result")
    }

    @Test
    fun malformedControlMessageDoesNotExposeRawText() {
        withAgent(
            handler = {
                incoming.receive()
                send(Frame.Text("""not-json {"type":"error","message":"secret-value"}"""))
            },
        ) { client, scope, wsUrl ->
            withTimeout(AWAIT_TIMEOUT_MILLIS) {
                val failure =
                    assertFailsWith<LichVmException> {
                        connect(client, scope, wsUrl)
                    }
                assertEquals("Lich MicroVM sent an invalid control message", failure.message)
                assertFalse(failure.message.orEmpty().contains("secret-value"))
            }
        }
    }

    @Test
    fun reassemblesGameBytesAndSeparatesLogs() {
        val logReceived = CompletableDeferred<String>()
        val release = CompletableDeferred<Unit>()

        withAgent(
            handler = {
                incoming.receive()

                send(Frame.Text("""{"type":"started"}"""))

                send(
                    Frame.Binary(
                        fin = true,
                        data = byteArrayOf(0, 0x41, 0x92.toByte()),
                    ),
                )

                send(
                    Frame.Binary(
                        fin = true,
                        data = byteArrayOf(1) + "diagnostic".encodeToByteArray(),
                    ),
                )

                send(
                    Frame.Binary(
                        fin = true,
                        data = byteArrayOf(0, 0x42, 0x0d),
                    ),
                )

                send(
                    Frame.Binary(
                        fin = true,
                        data = byteArrayOf(0, 0x0a, 0x43, 0x0a),
                    ),
                )

                send(Frame.Text("""{"type":"exit","character":"Aether","code":0}"""))
                // Keep the peer open until the client has observed EOF, so peer close cannot
                // satisfy the assertion if the client ignores the exit control frame.
                release.await()
            },
        ) { client, scope, wsUrl ->
            val socket =
                withTimeout(AWAIT_TIMEOUT_MILLIS) {
                    connect(
                        client = client,
                        scope = scope,
                        wsUrl = wsUrl,
                        onLog = { logReceived.complete(it) },
                    )
                }

            try {
                withTimeout(AWAIT_TIMEOUT_MILLIS) {
                    // 0x92 is a right single quote in windows-1252, not UTF-8.
                    assertEquals("A’B", socket.readLine())
                    assertEquals("C", socket.readLine())
                    assertEquals("diagnostic", logReceived.await())

                    // Peer exit is EOF, not a locally initiated close.
                    assertNull(socket.readLine())
                    assertFalse(socket.isClosed)
                }
            } finally {
                release.complete(Unit)
                socket.close()
            }
        }
    }

    @Test
    fun outboundCommandStripsExactlyOnePrefixAndCloseSendsStop() {
        val firstCommand = CompletableDeferred<Frame>()
        val secondCommand = CompletableDeferred<Frame>()
        val thirdCommand = CompletableDeferred<Frame>()
        val stopFrame = CompletableDeferred<Frame>()

        withAgent(
            handler = {
                incoming.receive()

                send(Frame.Text("""{"type":"started"}"""))

                firstCommand.complete(incoming.receive())
                secondCommand.complete(incoming.receive())
                thirdCommand.complete(incoming.receive())
                stopFrame.complete(incoming.receive())
            },
        ) { client, scope, wsUrl ->
            val socket =
                withTimeout(AWAIT_TIMEOUT_MILLIS) {
                    connect(client, scope, wsUrl)
                }

            socket.write("<c>look\n")
            socket.write("<tag>value\n")
            socket.write("say —\n")

            socket.close()
            assertTrue(socket.isClosed)
            socket.close()

            withTimeout(AWAIT_TIMEOUT_MILLIS) {
                assertContentEquals(
                    byteArrayOf(0) + "look\n".encodeToByteArray(),
                    assertIs<Frame.Binary>(firstCommand.await()).data,
                )

                assertContentEquals(
                    byteArrayOf(0) + "<tag>value\n".encodeToByteArray(),
                    assertIs<Frame.Binary>(secondCommand.await()).data,
                )

                assertContentEquals(
                    byteArrayOf(0) + "say ".encodeToByteArray() + byteArrayOf(0x97.toByte(), '\n'.code.toByte()),
                    assertIs<Frame.Binary>(thirdCommand.await()).data,
                )

                val stop = assertIs<Frame.Text>(stopFrame.await())
                val stopJson = Json.parseToJsonElement(stop.readText()).jsonObject
                assertEquals("stop", stopJson.getValue("type").jsonPrimitive.content)
                assertEquals("request-1", stopJson.getValue("request_id").jsonPrimitive.content)
            }
        }
    }

    @Test
    fun closeWaitsForStoppedAndDeliversDatabasePayload() {
        val stopFrame = CompletableDeferred<Frame>()
        val stoppedOutcome = CompletableDeferred<LichVmStopResult>()
        val payload = "U1FMaXRlIGZvcm1hdCAzAAByZW1vdGUtZGI="

        withAgent(
            handler = {
                incoming.receive()
                send(Frame.Text("""{"type":"started","request_id":"request-1"}"""))

                val stop = assertIs<Frame.Text>(incoming.receive())
                stopFrame.complete(stop)
                val stopJson = Json.parseToJsonElement(stop.readText()).jsonObject
                val stopRequestId = stopJson.getValue("request_id").jsonPrimitive.content
                send(
                    Frame.Text(
                        """{"type":"stopped","request_id":"$stopRequestId","lich_db3_b64":"$payload"}""",
                    ),
                )
                for (frame in incoming) {
                    // Wait for the client to close after capturing the acknowledgement.
                }
            },
        ) { client, scope, wsUrl ->
            withTimeout(AWAIT_TIMEOUT_MILLIS) {
                val socket =
                    connect(
                        client = client,
                        scope = scope,
                        wsUrl = wsUrl,
                        onStopped = { stoppedOutcome.complete(it) },
                    )

                socket.close()

                val outcome = assertIs<LichVmStopResult.Stopped>(withTimeout(AWAIT_TIMEOUT_MILLIS) { stoppedOutcome.await() })
                assertEquals("request-1", outcome.requestId)
                assertEquals(payload, outcome.lichDb3Base64)
                assertFalse(outcome.toString().contains(payload))
                // The database payload is delivered once via onStopped; the socket keeps only a
                // payload-free completion result so disconnected tabs do not retain it.
                val summary = assertIs<LichVmStopResult.Stopped>(socket.awaitStopped())
                assertEquals("request-1", summary.requestId)
                assertTrue(summary.cleanShutdown)
                assertNull(summary.lichDb3Base64)
                assertFalse(summary.toString().contains(payload))

                val stop = assertIs<Frame.Text>(stopFrame.await())
                val stopJson = Json.parseToJsonElement(stop.readText()).jsonObject
                assertEquals("stop", stopJson.getValue("type").jsonPrimitive.content)
                assertEquals("request-1", stopJson.getValue("request_id").jsonPrimitive.content)
            }
        }
    }

    @Test
    fun closeReportsTimeoutWhenStoppedIsNotSent() {
        val clientClosed = CompletableDeferred<Unit>()
        val stoppedOutcome = CompletableDeferred<LichVmStopResult>()

        withAgent(
            handler = {
                incoming.receive()
                send(Frame.Text("""{"type":"started"}"""))
                incoming.receive()
                for (frame in incoming) {
                    // Keep the socket open without acknowledging stop.
                }
                clientClosed.complete(Unit)
            },
        ) { client, scope, wsUrl ->
            withTimeout(AWAIT_TIMEOUT_MILLIS) {
                val socket =
                    connect(
                        client = client,
                        scope = scope,
                        wsUrl = wsUrl,
                        onStopped = { stoppedOutcome.complete(it) },
                        stopAckTimeoutMillis = 100,
                    )

                socket.close()

                assertEquals(
                    LichVmStopResult.TimedOut,
                    withTimeout(AWAIT_TIMEOUT_MILLIS) { stoppedOutcome.await() },
                )
                assertEquals(LichVmStopResult.TimedOut, socket.awaitStopped())
                clientClosed.await()
            }
        }
    }

    @Test
    fun unsolicitedStoppedBeforeCloseIsIgnored() {
        val logReceived = CompletableDeferred<String>()
        val stoppedOutcome = CompletableDeferred<LichVmStopResult>()
        val payload = "U1FMaXRlIGZvcm1hdCAzAAB1bnNvbGljaXRlZA=="

        withAgent(
            handler = {
                incoming.receive()
                send(Frame.Text("""{"type":"started"}"""))
                send(
                    Frame.Text(
                        """{"type":"stopped","request_id":"request-1","lich_db3_b64":"$payload"}""",
                    ),
                )
                send(Frame.Binary(fin = true, data = byteArrayOf(1) + "after-unsolicited".encodeToByteArray()))
                for (frame in incoming) {
                    // Keep the connection open without answering the client's stop.
                }
            },
        ) { client, scope, wsUrl ->
            withTimeout(AWAIT_TIMEOUT_MILLIS) {
                val socket =
                    connect(
                        client = client,
                        scope = scope,
                        wsUrl = wsUrl,
                        onLog = { logReceived.complete(it) },
                        onStopped = { stoppedOutcome.complete(it) },
                        stopAckTimeoutMillis = 100,
                    )
                // The reader processed the unsolicited stopped before this later log frame.
                assertEquals("after-unsolicited", logReceived.await())

                socket.closeAndAwait()

                assertEquals(LichVmStopResult.TimedOut, stoppedOutcome.await())
                assertEquals(LichVmStopResult.TimedOut, socket.awaitStopped())
            }
        }
    }

    @Test
    fun stoppedWithMismatchedRequestIdIsIgnored() {
        val stoppedOutcome = CompletableDeferred<LichVmStopResult>()
        val payload = "U1FMaXRlIGZvcm1hdCAzAABtaXNtYXRjaGVk"

        withAgent(
            handler = {
                incoming.receive()
                send(Frame.Text("""{"type":"started"}"""))
                incoming.receive()
                send(
                    Frame.Text(
                        """{"type":"stopped","request_id":"other-request","lich_db3_b64":"$payload"}""",
                    ),
                )
                for (frame in incoming) {
                    // Drain until the client closes after the handshake timeout.
                }
            },
        ) { client, scope, wsUrl ->
            withTimeout(AWAIT_TIMEOUT_MILLIS) {
                val socket =
                    connect(
                        client = client,
                        scope = scope,
                        wsUrl = wsUrl,
                        onStopped = { stoppedOutcome.complete(it) },
                        stopAckTimeoutMillis = 100,
                    )

                socket.closeAndAwait()

                assertEquals(LichVmStopResult.TimedOut, stoppedOutcome.await())
                assertEquals(LichVmStopResult.TimedOut, socket.awaitStopped())
            }
        }
    }

    @Test
    fun closeAndAwaitWaitsForStopCallbackToFinish() {
        val callbackEntered = CompletableDeferred<Unit>()
        val releaseCallback = CompletableDeferred<Unit>()

        withAgent(
            handler = {
                incoming.receive()
                send(Frame.Text("""{"type":"started"}"""))
                val stop = assertIs<Frame.Text>(incoming.receive())
                val stopRequestId =
                    Json
                        .parseToJsonElement(stop.readText())
                        .jsonObject
                        .getValue("request_id")
                        .jsonPrimitive
                        .content
                send(Frame.Text("""{"type":"stopped","request_id":"$stopRequestId"}"""))
                for (frame in incoming) {
                    // Wait for the client to close after its callback completes.
                }
            },
        ) { client, scope, wsUrl ->
            withTimeout(AWAIT_TIMEOUT_MILLIS) {
                val socket =
                    connect(
                        client = client,
                        scope = scope,
                        wsUrl = wsUrl,
                        onStopped = {
                            callbackEntered.complete(Unit)
                            releaseCallback.await()
                        },
                    )

                val closing = async { socket.closeAndAwait() }
                withTimeout(AWAIT_TIMEOUT_MILLIS) { callbackEntered.await() }
                assertFalse(closing.isCompleted, "closeAndAwait returned before the stop callback finished")

                releaseCallback.complete(Unit)
                withTimeout(AWAIT_TIMEOUT_MILLIS) { closing.await() }
            }
        }
    }

    @Test
    fun abnormalDisconnectReportsDisconnectedWithoutStoppedPayload() {
        val stoppedOutcome = CompletableDeferred<LichVmStopResult>()

        withAgent(
            handler = {
                incoming.receive()
                send(Frame.Text("""{"type":"started"}"""))
                close()
            },
        ) { client, scope, wsUrl ->
            withTimeout(AWAIT_TIMEOUT_MILLIS) {
                val socket =
                    connect(
                        client = client,
                        scope = scope,
                        wsUrl = wsUrl,
                        onStopped = { stoppedOutcome.complete(it) },
                    )

                assertEquals(
                    LichVmStopResult.Disconnected,
                    withTimeout(AWAIT_TIMEOUT_MILLIS) { stoppedOutcome.await() },
                )
                assertEquals(LichVmStopResult.Disconnected, socket.awaitStopped())
                assertFalse(socket.isClosed)
                socket.close()
            }
        }
    }

    @Test
    fun serverCloseBeforeStartedFailsConnection() {
        withAgent(
            handler = {
                incoming.receive()
                close()
            },
        ) { client, scope, wsUrl ->
            withTimeout(AWAIT_TIMEOUT_MILLIS) {
                assertFailsWith<LichVmException> {
                    connect(client, scope, wsUrl)
                }
            }
        }
    }

    @Test
    fun gameDataBeforeStartedFailsConnection() {
        withAgent(
            handler = {
                incoming.receive()
                send(
                    Frame.Binary(
                        fin = true,
                        data = byteArrayOf(0) + "too early".encodeToByteArray(),
                    ),
                )
            },
        ) { client, scope, wsUrl ->
            withTimeout(AWAIT_TIMEOUT_MILLIS) {
                val failure =
                    assertFailsWith<LichVmException> {
                        connect(client, scope, wsUrl)
                    }
                assertEquals("Game data received before agent startup", failure.message)
            }
        }
    }

    @Test
    fun logCallbackFailureDoesNotEndTheGameStream() {
        withAgent(
            handler = {
                incoming.receive()

                send(Frame.Text("""{"type":"started"}"""))
                send(
                    Frame.Binary(
                        fin = true,
                        data = byteArrayOf(1) + "boom".encodeToByteArray(),
                    ),
                )
                send(
                    Frame.Binary(
                        fin = true,
                        data = byteArrayOf(0) + "ok\n".encodeToByteArray(),
                    ),
                )
                send(Frame.Text("""{"type":"exit"}"""))
            },
        ) { client, scope, wsUrl ->
            val socket =
                withTimeout(AWAIT_TIMEOUT_MILLIS) {
                    connect(
                        client = client,
                        scope = scope,
                        wsUrl = wsUrl,
                        onLog = { error("log sink failed") },
                    )
                }

            try {
                withTimeout(AWAIT_TIMEOUT_MILLIS) {
                    assertEquals("ok", socket.readLine())
                    assertNull(socket.readLine())
                }
            } finally {
                socket.close()
            }
        }
    }

    @Test
    fun errorAfterStartedFailsTheReadWithSanitizedMessage() {
        val release = CompletableDeferred<Unit>()
        withAgent(
            handler = {
                incoming.receive()

                send(Frame.Text("""{"type":"started"}"""))
                send(Frame.Text("""{"type":"error","message":"agent died KEY=leaked-key"}"""))
                // Keep the peer open until the client has observed the failure.
                release.await()
            },
        ) { client, scope, wsUrl ->
            val socket =
                withTimeout(AWAIT_TIMEOUT_MILLIS) {
                    connect(client, scope, wsUrl)
                }

            try {
                withTimeout(AWAIT_TIMEOUT_MILLIS) {
                    val failure = assertFailsWith<IOException> { socket.readLine() }
                    val message = failure.message.orEmpty()
                    assertTrue(message.contains("agent died"), "unexpected failure: $message")
                    assertFalse(message.contains("leaked-key"), "SAL key leaked: $message")
                    assertTrue(message.contains("[REDACTED]"), "no redaction marker in: $message")
                    assertFalse(socket.isClosed)
                }
            } finally {
                release.complete(Unit)
                socket.close()
            }
        }
    }

    @Test
    fun localCloseDuringInFlightGameWriteReceivesStoppedAndFinalizesTheStream() {
        val beforeLog = CompletableDeferred<Unit>()
        val afterLog = CompletableDeferred<String>()
        val stopFrame = CompletableDeferred<Frame>()
        val stoppedOutcome = CompletableDeferred<LichVmStopResult>()
        val clientClosed = CompletableDeferred<Unit>()
        val payload = ByteArray(2 * 1024 * 1024) { 'A'.code.toByte() }
        val stoppedPayload = "U1FMaXRlIGZvcm1hdCAzAAByZW1vdGUtZGI="

        withAgent(
            handler = {
                incoming.receive()

                send(Frame.Text("""{"type":"started"}"""))
                send(Frame.Binary(fin = true, data = byteArrayOf(1) + "before".encodeToByteArray()))
                send(Frame.Binary(fin = true, data = byteArrayOf(0) + payload))
                send(Frame.Binary(fin = true, data = byteArrayOf(1) + "after".encodeToByteArray()))

                val stop = assertIs<Frame.Text>(incoming.receive())
                stopFrame.complete(stop)
                val stopRequestId =
                    Json
                        .parseToJsonElement(stop.readText())
                        .jsonObject
                        .getValue("request_id")
                        .jsonPrimitive
                        .content
                send(
                    Frame.Text(
                        """{"type":"stopped","request_id":"$stopRequestId","lich_db3_b64":"$stoppedPayload"}""",
                    ),
                )
                for (frame in incoming) {
                    // Drain until the peer closes after the stop.
                }
                clientClosed.complete(Unit)
            },
        ) { client, scope, wsUrl ->
            val socket =
                withTimeout(AWAIT_TIMEOUT_MILLIS) {
                    connect(
                        client = client,
                        scope = scope,
                        wsUrl = wsUrl,
                        onLog = { message ->
                            if (message == "before") beforeLog.complete(Unit)
                            if (message == "after") afterLog.complete(message)
                        },
                        onStopped = { stoppedOutcome.complete(it) },
                        stopAckTimeoutMillis = AWAIT_TIMEOUT_MILLIS,
                    )
                }

            try {
                withTimeout(AWAIT_TIMEOUT_MILLIS) { beforeLog.await() }
                // With no consumer reading the game stream, the writer is parked on the 2 MiB
                // frame, but the reader must stay free to receive later control and log frames.
                assertEquals("after", withTimeout(AWAIT_TIMEOUT_MILLIS) { afterLog.await() })

                socket.close()

                val outcome =
                    assertIs<LichVmStopResult.Stopped>(
                        withTimeout(AWAIT_TIMEOUT_MILLIS) { stoppedOutcome.await() },
                    )
                assertEquals(stoppedPayload, outcome.lichDb3Base64)
                assertEquals(true, outcome.cleanShutdown)

                withTimeout(AWAIT_TIMEOUT_MILLIS) {
                    val stop = assertIs<Frame.Text>(stopFrame.await())
                    val stopJson = Json.parseToJsonElement(stop.readText()).jsonObject
                    assertEquals("stop", stopJson.getValue("type").jsonPrimitive.content)
                    assertEquals("request-1", stopJson.getValue("request_id").jsonPrimitive.content)
                    clientClosed.await()
                }

                var received = 0
                while (true) {
                    val chunk = socket.readAvailable()
                    if (chunk == null) break
                    received += chunk.length
                }
                assertEquals(payload.size, received)
            } finally {
                socket.close()
            }
        }
    }

    @Test
    fun cancellingStartupClosesTheUpgradeWhileTheSharedClientStaysOpen() =
        runBlocking {
            val server = ServerSocket(0, 50, InetAddress.getLoopbackAddress())
            val requestReceived = CompletableDeferred<Unit>()
            val connectionClosed = CompletableDeferred<Unit>()
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            val serverJob =
                scope.launch(Dispatchers.IO) {
                    server.accept().use { socket ->
                        val input = socket.getInputStream()
                        readHttpHead(input)
                        requestReceived.complete(Unit)
                        runCatching {
                            while (input.read() != -1) {
                                // Wait for the client to abandon the upgrade.
                            }
                        }
                        connectionClosed.complete(Unit)
                    }
                    server.accept().use { socket ->
                        val input = socket.getInputStream()
                        readHttpHead(input)
                        val response = "HTTP/1.1 200 OK\r\nContent-Length: 2\r\nConnection: close\r\n\r\nok"
                        socket.getOutputStream().write(response.encodeToByteArray())
                        socket.getOutputStream().flush()
                    }
                }
            val client =
                HttpClient(CIO) {
                    install(WebSockets)
                }
            val wsUrl = "ws://127.0.0.1:${server.localPort}/v1/ws"
            try {
                withTimeout(AWAIT_TIMEOUT_MILLIS) {
                    val connecting = scope.launch { connect(client, scope, wsUrl) }
                    requestReceived.await()
                    assertFalse(connecting.isCompleted)

                    connecting.cancelAndJoin()
                    connectionClosed.await()

                    assertTrue(
                        client.coroutineContext[Job]?.isActive == true,
                        "cancelling one connection closed the shared client",
                    )
                    val response = client.get("http://127.0.0.1:${server.localPort}/health")
                    assertEquals("ok", response.bodyAsText())
                }
            } finally {
                scope.cancel()
                serverJob.cancel()
                client.close()
                server.close()
            }
        }

    @Test
    fun redirectDoesNotReceiveBearerTokenOrStartFrame() =
        runBlocking {
            val redirectedAuthorization = CompletableDeferred<String?>()
            val redirectedStart = CompletableDeferred<Frame>()
            val server =
                embeddedServer(ServerCIO, port = 0) {
                    install(ServerWebSockets)
                    routing {
                        get("/v1/ws") {
                            call.respondRedirect("/redirected")
                        }
                        webSocket("/redirected") {
                            redirectedAuthorization.complete(
                                call.request.headers[HttpHeaders.Authorization],
                            )
                            redirectedStart.complete(incoming.receive())
                            send(Frame.Text("""{"type":"error","message":"redirected"}"""))
                        }
                    }
                }.start(wait = false)
            val client =
                HttpClient(CIO) {
                    install(WebSockets)
                }
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            try {
                val port =
                    server.engine
                        .resolvedConnectors()
                        .first()
                        .port
                withTimeout(AWAIT_TIMEOUT_MILLIS) {
                    assertFailsWith<LichVmException> {
                        connect(client, scope, "ws://127.0.0.1:$port/v1/ws")
                    }
                }
                assertFalse(
                    redirectedAuthorization.isCompleted,
                    "redirected endpoint received the bearer credential",
                )
                assertFalse(
                    redirectedStart.isCompleted,
                    "redirected endpoint received the SAL-bearing start frame",
                )
            } finally {
                scope.cancel()
                client.close()
                server.stop(gracePeriodMillis = 0, timeoutMillis = 1000)
            }
        }

    @Test
    fun rejectsNonWebSocketAndCredentialBearingUrls() =
        runBlocking {
            val client =
                HttpClient(CIO) {
                    install(WebSockets)
                }
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            try {
                for (
                url in
                listOf(
                    "http://example.invalid/v1/ws",
                    "ws://user:pass@example.invalid/v1/ws",
                    "ws:///v1/ws",
                    "wss:///v1/ws",
                    "ws://",
                    "ws:/v1/ws",
                    "not a url",
                )
                ) {
                    assertFailsWith<IllegalArgumentException>(url) {
                        LichVmSocket.connect(
                            client = client,
                            scope = scope,
                            wsUrl = url,
                            sessionToken = "test-session-token",
                            request = startRequest(),
                        )
                    }
                }
            } finally {
                scope.cancel()
                client.close()
            }
        }

    @Test
    fun rejectsHostlessUrlsBeforeStartingARequest() =
        runBlocking {
            val requests = AtomicInteger(0)
            val client =
                HttpClient(CIO) {
                    install(WebSockets)
                    install("requestCounter") {
                        sendPipeline.intercept(HttpSendPipeline.Before) {
                            requests.incrementAndGet()
                            throw IllegalStateException("request reached the transport")
                        }
                    }
                }
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            try {
                for (url in listOf("ws:///v1/ws", "wss:///v1/ws", "ws://", "ws:/v1/ws")) {
                    assertFailsWith<IllegalArgumentException>(url) {
                        LichVmSocket.connect(
                            client = client,
                            scope = scope,
                            wsUrl = url,
                            sessionToken = "test-session-token",
                            request = startRequest(),
                        )
                    }
                }
                assertEquals(0, requests.get(), "a hostless URL reached the transport")
            } finally {
                scope.cancel()
                client.close()
            }
        }

    @Test
    fun upgradeDoesNotInheritClientLoggingCredentials() {
        val logs = CopyOnWriteArrayList<String>()
        val capturingLogger =
            object : Logger {
                override fun log(message: String) {
                    logs += message
                }
            }
        val stopFrame = CompletableDeferred<Frame>()

        withAgent(
            handler = {
                incoming.receive()
                send(Frame.Text("""{"type":"started"}"""))
                stopFrame.complete(incoming.receive())
            },
            configureClient = {
                install(Logging) {
                    logger = capturingLogger
                    level = LogLevel.HEADERS
                }
            },
        ) { client, scope, wsUrl ->
            withTimeout(AWAIT_TIMEOUT_MILLIS) {
                val socket =
                    connect(
                        client = client,
                        scope = scope,
                        wsUrl = wsUrl,
                        sessionToken = "session-secret-token",
                        request = startRequest(key = "sal-secret-key"),
                    )
                socket.close()
                assertIs<Frame.Text>(stopFrame.await())

                assertTrue(logs.isEmpty(), "the credential-bearing upgrade was logged: $logs")

                // Positive control: the injected client still logs through the same logger.
                val healthUrl = wsUrl.replaceFirst("ws://", "http://").removeSuffix("/v1/ws") + "/health"
                assertEquals("ok", client.get(healthUrl).bodyAsText())
                assertTrue(logs.any { it.contains("REQUEST:") }, "the injected client's logger captured nothing")
                assertFalse(logs.any { it.contains("session-secret-token") }, "bearer token leaked: $logs")
                assertFalse(logs.any { it.contains("sal-secret-key") }, "SAL key leaked: $logs")
            }
        }
    }

    @Test
    fun closeCancelsGameStreamWhenReaderDoesNotStop() {
        val logEntered = CompletableDeferred<Unit>()
        val release = CountDownLatch(1)
        withAgent(
            handler = {
                incoming.receive()

                send(Frame.Text("""{"type":"started"}"""))
                send(Frame.Binary(fin = true, data = byteArrayOf(1) + "blocked".encodeToByteArray()))

                for (frame in incoming) {
                    // Drain until the client closes.
                }
            },
        ) { client, scope, wsUrl ->
            val socket =
                withTimeout(AWAIT_TIMEOUT_MILLIS) {
                    connect(
                        client = client,
                        scope = scope,
                        wsUrl = wsUrl,
                        onLog = {
                            logEntered.complete(Unit)
                            release.await()
                        },
                        stopAckTimeoutMillis = 100,
                    )
                }

            try {
                withTimeout(AWAIT_TIMEOUT_MILLIS) { logEntered.await() }

                coroutineScope {
                    val read = async { runCatching { socket.readLine() } }

                    // The reader is blocked in the log callback, so cleanup cannot join it and
                    // must cancel the game stream without waiting for the reader to finish.
                    socket.close()

                    val outcome = withTimeout(STREAM_CANCEL_TIMEOUT_MILLIS) { read.await() }
                    val failure = outcome.exceptionOrNull()
                    assertTrue(
                        failure is IOException,
                        "expected the game stream to be cancelled, got $outcome",
                    )
                }
            } finally {
                release.countDown()
                socket.close()
            }
        }
    }

    @Test
    fun cancellingScopeBeforeReaderRunsFailsStartupPromptly() {
        val startReceived = CompletableDeferred<Unit>()
        withAgent(
            handler = {
                incoming.receive()
                startReceived.complete(Unit)

                for (frame in incoming) {
                    // Wait for the client to close.
                }
            },
        ) { client, _, wsUrl ->
            val dispatcher = HoldSecondCallerDispatch(Thread.currentThread())
            val job = SupervisorJob()
            val scope = CoroutineScope(job + dispatcher)
            coroutineScope {
                val connecting =
                    async {
                        runCatching { connect(client, scope, wsUrl) }
                    }

                withTimeout(AWAIT_TIMEOUT_MILLIS) { startReceived.await() }
                // The reader task is scheduled but has not started; cancelling the scope must
                // still fail startup instead of waiting for the 30 second startup timeout.
                job.cancel()
                dispatcher.releaseHeld()

                val outcome = withTimeout(AWAIT_TIMEOUT_MILLIS) { connecting.await() }
                val failure = outcome.exceptionOrNull()
                assertIs<LichVmException>(failure)
                assertEquals("Lich MicroVM connection cancelled", failure.message)
            }
        }
    }

    @Test
    fun stripsOnlyOneLeadingCommandPrefix() {
        val cases =
            listOf(
                "<c>look\n" to "look\n",
                "<c><c>look\n" to "<c>look\n",
                "<c>say <hello>\n" to "say <hello>\n",
                "<tag>value\n" to "<tag>value\n",
                "<C>look\n" to "<C>look\n",
                " <c>look\n" to " <c>look\n",
                "look\n" to "look\n",
                "<c>look\r\n" to "look\r\n",
                "<c>\n" to "\n",
                "<" to "<",
                "<c" to "<c",
                "" to "",
            )

        for ((input, expected) in cases) {
            assertContentEquals(
                expected.encodeToByteArray(),
                stripCommandPrefix(input.encodeToByteArray()),
                "Unexpected transformation for: $input",
            )
        }
    }

    @Test
    fun commandNormalizationPreservesWindows1252Bytes() {
        val payload =
            byteArrayOf(
                0x41,
                0x92.toByte(),
                0x42,
                0x0a,
            )

        val command = "<c>".encodeToByteArray() + payload

        assertContentEquals(
            payload,
            stripCommandPrefix(command),
        )
    }

    @Test
    fun twoCharactersRouteChannelsOverOneSessionAndStopOnceOnLastClose() {
        val logs = CopyOnWriteArrayList<Pair<Int, String>>()
        withAgent(
            handler = {
                val start = assertIs<Frame.Text>(incoming.receive())
                val json = Json.parseToJsonElement(start.readText()).jsonObject
                assertEquals(2, json.getValue("characters").jsonArray.size)
                send(
                    Frame.Text(
                        """{"type":"started","request_id":"request-1","characters":[{"index":0,"name":"Aether","game_code":"GS3"},{"index":1,"name":"Beryl","game_code":"GS3"}]}""",
                    ),
                )

                val firstInput = assertIs<Frame.Binary>(incoming.receive())
                assertEquals(0, firstInput.data[0].toInt())
                assertContentEquals("one".encodeToByteArray(), firstInput.data.copyOfRange(1, firstInput.data.size))
                val secondInput = assertIs<Frame.Binary>(incoming.receive())
                assertEquals(2, secondInput.data[0].toInt())
                assertContentEquals("two".encodeToByteArray(), secondInput.data.copyOfRange(1, secondInput.data.size))

                send(Frame.Binary(true, byteArrayOf(0) + "hello0\n".encodeToByteArray()))
                send(Frame.Binary(true, byteArrayOf(2) + "hello1\n".encodeToByteArray()))
                send(Frame.Binary(true, byteArrayOf(1) + "log-zero".encodeToByteArray()))
                send(Frame.Binary(true, byteArrayOf(3) + "log-one".encodeToByteArray()))
                send(Frame.Text("""{"type":"exit","character":0,"code":0}"""))
                send(Frame.Binary(true, byteArrayOf(2) + "after-exit\n".encodeToByteArray()))

                val stop = assertIs<Frame.Text>(incoming.receive())
                val requestId =
                    Json
                        .parseToJsonElement(stop.readText())
                        .jsonObject
                        .getValue("request_id")
                        .jsonPrimitive
                        .content
                send(Frame.Text("""{"type":"stopped","request_id":"$requestId"}"""))
                for (frame in incoming) {
                    // Drain until the peer closes after the stop.
                }
            },
        ) { client, scope, wsUrl ->
            withTimeout(AWAIT_TIMEOUT_MILLIS) {
                val request =
                    LichVmStartRequest(
                        requestId = "request-1",
                        characters =
                            listOf(
                                LichVmCharacter(
                                    name = "Aether",
                                    gameCode = "GS3",
                                    sal = listOf("GAME=STORM", "GAMECODE=GS3", "KEY=test-key"),
                                ),
                                LichVmCharacter(
                                    name = "Beryl",
                                    gameCode = "GS3",
                                    sal = listOf("GAME=STORM", "GAMECODE=GS3", "KEY=other-key"),
                                ),
                            ),
                    )
                val sockets =
                    LichVmSocket.connectCharacters(
                        client = client,
                        scope = scope,
                        wsUrl = wsUrl,
                        sessionToken = "test-session-token",
                        request = request,
                        onLog = { index, line -> logs += index to line },
                    )
                assertEquals(listOf(0, 1), sockets.map { it.characterIndex })
                val (first, second) = sockets

                first.write("one")
                second.write("two")
                assertEquals("hello0", first.readLine())
                assertEquals("hello1", second.readLine())
                assertEquals("after-exit", second.readLine())
                // The peer exit ended only character 0's stream.
                assertNull(first.readLine())
                assertTrue(logs.contains(0 to "log-zero"))
                assertTrue(logs.contains(1 to "log-one"))

                first.closeAndAwait()
                assertTrue(first.isClosed)
                assertFalse(second.isClosed)
                assertFailsWith<IOException> { first.write("closed") }

                // Closing the last character sends the single session stop.
                second.closeAndAwait()
                assertTrue(second.isClosed)
                val summary = assertIs<LichVmStopResult.Stopped>(second.awaitStopped())
                assertEquals("request-1", summary.requestId)
                assertTrue(summary.cleanShutdown)
            }
        }
    }

    private suspend fun connect(
        client: HttpClient,
        scope: CoroutineScope,
        wsUrl: String,
        sessionToken: String = "test-session-token",
        request: LichVmStartRequest = startRequest(),
        onLog: (String) -> Unit = {},
        onLogFile: suspend (LichVmControl.LogFile) -> Unit = {},
        onStopped: suspend (LichVmStopResult) -> Unit = {},
        stopAckTimeoutMillis: Long = 10_000L,
    ): LichVmSocket =
        LichVmSocket.connect(
            client = client,
            scope = scope,
            wsUrl = wsUrl,
            sessionToken = sessionToken,
            request = request,
            onLog = onLog,
            onLogFile = onLogFile,
            onStopped = onStopped,
            stopAckTimeoutMillis = stopAckTimeoutMillis,
        )

    private fun startRequest(
        key: String = "test-key",
        scripts: String? = null,
        database: String? = null,
    ) = LichVmStartRequest(
        requestId = "request-1",
        characters =
            listOf(
                LichVmCharacter(
                    name = "Aether",
                    gameCode = "GS3",
                    sal =
                        listOf(
                            "GAME=STORM",
                            "GAMECODE=GS3",
                            "KEY=$key",
                        ),
                ),
            ),
        scriptsTarGzBase64 = scripts,
        lichDb3Base64 = database,
    )

    private suspend fun readHttpHead(input: InputStream) {
        var state = 0
        while (true) {
            val byte = input.read()
            if (byte == -1) return
            when {
                byte == '\r'.code && (state == 0 || state == 2) -> state++
                byte == '\n'.code && (state == 1 || state == 3) -> state++
                byte == '\r'.code -> state = 1
                else -> state = 0
            }
            if (state == 4) return
        }
    }

    private fun withAgent(
        handler: suspend DefaultWebSocketServerSession.() -> Unit,
        configureClient: HttpClientConfig<CIOEngineConfig>.() -> Unit = {},
        test: suspend (HttpClient, CoroutineScope, String) -> Unit,
    ) = runBlocking {
        val server =
            embeddedServer(ServerCIO, port = 0) {
                install(ServerWebSockets)
                routing {
                    get("/health") {
                        call.respondText("ok")
                    }
                    webSocket("/v1/ws") {
                        handler()
                    }
                }
            }.start(wait = false)
        val client =
            HttpClient(CIO) {
                install(WebSockets)
                configureClient()
            }
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val port =
                server.engine
                    .resolvedConnectors()
                    .first()
                    .port
            test(client, scope, "ws://127.0.0.1:$port/v1/ws")
        } finally {
            scope.cancel()
            client.close()
            server.stop(gracePeriodMillis = 0, timeoutMillis = 1000)
        }
    }

    private companion object {
        const val AWAIT_TIMEOUT_MILLIS = 5_000L
        const val STREAM_CANCEL_TIMEOUT_MILLIS = 10_000L
    }
}

// Delegates to Dispatchers.Default, except for the second task scheduled from the caller's thread
// (the reader launch), which is held so the reader never enters its body before cancellation.
private class HoldSecondCallerDispatch(
    private val callerThread: Thread,
) : CoroutineDispatcher() {
    private val lock = Any()
    private var callerDispatches = 0
    private val held = mutableListOf<Runnable>()

    override fun dispatch(
        context: CoroutineContext,
        block: Runnable,
    ) {
        val hold =
            synchronized(lock) {
                if (Thread.currentThread() === callerThread) {
                    callerDispatches++
                    callerDispatches == 2
                } else {
                    false
                }
            }
        if (hold) {
            synchronized(lock) { held += block }
        } else {
            Dispatchers.Default.dispatch(context, block)
        }
    }

    fun releaseHeld() {
        val tasks = synchronized(lock) { held.toList().also { held.clear() } }
        for (task in tasks) {
            Dispatchers.Default.dispatch(EmptyCoroutineContext, task)
        }
    }
}
