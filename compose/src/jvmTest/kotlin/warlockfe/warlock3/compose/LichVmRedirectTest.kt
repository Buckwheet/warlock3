package warlockfe.warlock3.compose

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import warlockfe.warlock3.core.lichvm.LichVmResult
import java.net.InetAddress
import java.net.ServerSocket
import java.net.SocketException
import java.nio.file.Files
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

class LichVmRedirectTest {
    @Test
    fun createLichVmApiDoesNotFollowASameOriginGetRedirect() =
        runBlocking {
            val dir = Files.createTempDirectory("lich-vm-redirect-test")
            val requests = CopyOnWriteArrayList<String>()
            val server = ServerSocket(0, 10, InetAddress.getByName("127.0.0.1"))
            val port = server.localPort
            val serverJob =
                launch(Dispatchers.IO) {
                    while (isActive) {
                        val socket =
                            try {
                                server.accept()
                            } catch (_: SocketException) {
                                break
                            }
                        socket.use { client ->
                            val reader = client.getInputStream().bufferedReader(Charsets.ISO_8859_1)
                            val requestLine = reader.readLine() ?: return@use
                            while (true) {
                                val line = reader.readLine() ?: break
                                if (line.isEmpty()) break
                            }
                            val path = requestLine.split(" ").getOrNull(1).orEmpty()
                            requests += path
                            val response =
                                if (path == "/v1/sessions/session-123") {
                                    "HTTP/1.1 302 Found\r\n" +
                                        "Location: http://127.0.0.1:$port/redirect-target\r\n" +
                                        "Content-Length: 0\r\n" +
                                        "Connection: close\r\n\r\n"
                                } else {
                                    val body =
                                        """{"session_id":"session-123","state":"ready","machine_id":"machine-123","region":"iad","created_at":"2026-01-01T12:00:00Z"}"""
                                    "HTTP/1.1 200 OK\r\n" +
                                        "Content-Type: application/json\r\n" +
                                        "Content-Length: ${body.toByteArray().size}\r\n" +
                                        "Connection: close\r\n\r\n$body"
                                }
                            client.getOutputStream().apply {
                                write(response.toByteArray(Charsets.UTF_8))
                                flush()
                            }
                        }
                    }
                }
            try {
                val container = testAppContainer(dir, Dispatchers.IO)
                try {
                    val api = container.createLichVmApi("http://127.0.0.1:$port")
                    val result = api.getSession("session-123", SESSION_TOKEN)
                    val error = assertIs<LichVmResult.Error>(result)
                    assertTrue(error.message.contains("302"), error.message)
                    assertEquals(listOf("/v1/sessions/session-123"), requests.toList())
                } finally {
                    container.externalScope.cancel()
                    container.close()
                }
            } finally {
                server.close()
                serverJob.cancelAndJoin()
                deleteTestDir(dir)
            }
        }

    private companion object {
        const val SESSION_TOKEN = "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef"
    }
}
