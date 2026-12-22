import io.ktor.client.HttpClient
import io.ktor.client.engine.cio.CIO
import io.ktor.client.plugins.websocket.WebSockets
import io.ktor.server.application.install
import io.ktor.server.engine.embeddedServer
import io.ktor.server.routing.routing
import io.ktor.server.websocket.webSocket
import io.ktor.websocket.Frame
import io.ktor.websocket.close
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import warlockfe.warlock3.core.lichvm.JvmLichVmUploadPreparer
import warlockfe.warlock3.core.lichvm.LichVmCharacter
import warlockfe.warlock3.core.lichvm.LichVmStartRequest
import warlockfe.warlock3.core.lichvm.LichVmUploadSettings
import warlockfe.warlock3.wrayth.network.LichVmSocket
import java.io.File
import java.nio.file.Files
import java.nio.file.Path
import java.util.Random
import java.util.concurrent.TimeUnit
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import io.ktor.server.cio.CIO as ServerCIO
import io.ktor.server.websocket.WebSockets as ServerWebSockets

/**
 * Runs the real upload preparation, start-frame serialization and WebSocket send in a child JVM
 * limited to the desktop app's 256 MiB heap, using an incompressible combined maximum-size upload.
 */
class LichVmMaxUploadMemoryTest {
    private lateinit var root: Path

    @BeforeTest
    fun setUp() {
        root = Files.createTempDirectory("lichvm-max-upload-memory")
    }

    @AfterTest
    fun tearDown() {
        root.toFile().deleteRecursively()
    }

    @Test
    fun combinedMaximumUploadFitsThePackagedHeap() =
        runBlocking {
            val scripts = Files.createDirectory(root.resolve("scripts"))
            writeRandom(scripts.resolve("large.lic"), MAX_SCRIPT_BYTES)
            val database = root.resolve("lich.db3")
            writeRandom(
                database,
                MAX_DATABASE_BYTES,
                "SQLite format 3\u0000".encodeToByteArray(),
            )

            val received = CompletableDeferred<Int>()
            val server =
                embeddedServer(ServerCIO, port = 0) {
                    install(ServerWebSockets)
                    routing {
                        webSocket("/v1/ws") {
                            val frame = incoming.receive() as Frame.Text
                            val data = frame.data
                            assertEquals('{'.code.toByte(), data[0])
                            assertTrue(data.size > 30 * 1024 * 1024, "combined upload frame was only ${data.size} bytes")
                            assertTrue(
                                data
                                    .copyOfRange(data.size - 20, data.size)
                                    .decodeToString()
                                    .endsWith("\"type\":\"start\"}"),
                            )
                            received.complete(data.size)
                            send(Frame.Text("""{"type":"started"}"""))
                            incoming.receiveCatching()
                            close()
                        }
                    }
                }.start(wait = false)
            val port =
                server.engine
                    .resolvedConnectors()
                    .first()
                    .port
            try {
                val java =
                    File(
                        System.getProperty("java.home"),
                        "bin/java" + if (File.separatorChar == '\\') ".exe" else "",
                    ).absolutePath
                val classpath = System.getProperty("java.class.path")
                check(classpath.isNotBlank()) { "test JVM must expose its classpath" }
                val process =
                    ProcessBuilder(
                        java,
                        "-Xms48m",
                        "-Xmx256m",
                        "-XX:+UseG1GC",
                        "-cp",
                        classpath,
                        "LichVmMaxUploadProbe",
                        scripts.toString(),
                        database.toString(),
                        "ws://127.0.0.1:$port/v1/ws",
                    ).redirectErrorStream(true).start()
                val output = process.inputStream.bufferedReader().use { it.readText() }
                assertTrue(process.waitFor(120, TimeUnit.SECONDS), "upload probe timed out:\n$output")
                assertEquals(0, process.exitValue(), "upload probe failed:\n$output")
                assertFalse("OutOfMemoryError" in output, output)
                assertTrue("PROBE_OK" in output, output)
                val bytes = withTimeout(10_000) { received.await() }
                assertTrue(bytes > 30 * 1024 * 1024, "combined maximum upload frame was only $bytes bytes")
            } finally {
                server.stop(gracePeriodMillis = 0, timeoutMillis = 1_000)
            }
        }

    private fun writeRandom(
        path: Path,
        size: Long,
        header: ByteArray = byteArrayOf(),
    ) {
        val random = Random(0x5EED)
        val buffer = ByteArray(64 * 1024)
        Files.newOutputStream(path).use { output ->
            output.write(header)
            var remaining = size - header.size
            while (remaining > 0) {
                random.nextBytes(buffer)
                val count = minOf(buffer.size.toLong(), remaining).toInt()
                output.write(buffer, 0, count)
                remaining -= count
            }
        }
    }

    private companion object {
        const val MAX_SCRIPT_BYTES = 16L * 1024 * 1024
        const val MAX_DATABASE_BYTES = 8L * 1024 * 1024
    }
}

object LichVmMaxUploadProbe {
    @JvmStatic
    fun main(args: Array<String>) {
        check(Runtime.getRuntime().maxMemory() <= 256L * 1024 * 1024) {
            "probe must run with the packaged 256 MiB heap"
        }
        val scriptsDirectory = args[0]
        val databasePath = args[1]
        val wsUrl = args[2]
        runBlocking {
            val uploads =
                JvmLichVmUploadPreparer(Dispatchers.IO).prepare(
                    LichVmUploadSettings(
                        uploadScripts = true,
                        uploadDatabase = true,
                        scriptsDirectory = scriptsDirectory,
                        databasePath = databasePath,
                    ),
                )
            check(uploads.scriptsTarGzB64 != null && uploads.lichDb3B64 != null) { "probe uploads were omitted" }
            val request =
                LichVmStartRequest(
                    requestId = "request-1",
                    characters =
                        listOf(
                            LichVmCharacter(
                                name = "Aether",
                                gameCode = "GS3",
                                sal = listOf("GAME=GS3", "KEY=probe-key"),
                            ),
                        ),
                    scriptsTarGzBase64 = uploads.scriptsTarGzB64,
                    lichDb3Base64 = uploads.lichDb3B64,
                )
            val client = HttpClient(CIO) { install(WebSockets) }
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            try {
                val socket =
                    LichVmSocket.connect(
                        client = client,
                        scope = scope,
                        wsUrl = wsUrl,
                        sessionToken = "test-session-token",
                        request = request,
                    )
                socket.close()
            } finally {
                scope.cancel()
                client.close()
            }
        }
        println("PROBE_OK")
    }
}
