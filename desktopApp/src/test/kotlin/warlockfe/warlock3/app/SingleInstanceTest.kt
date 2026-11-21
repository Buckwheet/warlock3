package warlockfe.warlock3.app

import co.touchlab.kermit.Logger
import java.io.File
import java.net.ServerSocket
import java.nio.file.Files
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class SingleInstanceTest {
    private val logger = Logger.withTag("SingleInstanceTest")

    @Test
    fun `payload round-trips every field`() {
        val request =
            LaunchRequest(
                autoConnectName = "Bob & Alice / 100% = \"best\"",
                width = 1280,
                height = 720,
                positionX = -4,
                positionY = 99,
                host = "game.example.com",
                port = 4900,
                key = "KEY+/=&% \u00fc",
                salFile = "/tmp/My Games/a&b.sal",
                sgeHost = "eaccess.play.net",
                sgePort = 7910,
                sgeSecure = false,
                exitOnDisconnect = true,
            )

        assertEquals(request, LaunchRequest.fromPayload(request.toPayload()))
    }

    @Test
    fun `payload round-trips an empty request`() {
        assertEquals(LaunchRequest(), LaunchRequest.fromPayload(LaunchRequest().toPayload()))
    }

    @Test
    fun `payload tolerates a BOM, blank lines and bad numbers`() {
        val request = LaunchRequest(autoConnectName = "Alice", key = "secret")
        assertEquals(request, LaunchRequest.fromPayload("\uFEFF" + request.toPayload()))
        assertNull(LaunchRequest.fromPayload(""))
        assertNull(LaunchRequest.fromPayload("\uFEFF"))

        val decoded = LaunchRequest.fromPayload("width=wide&height=720&port=nope&sgeSecure=sometimes")
        assertEquals(null, decoded?.width)
        assertEquals(720, decoded?.height)
        assertEquals(null, decoded?.port)
        assertEquals(null, decoded?.sgeSecure)
        assertEquals(false, decoded?.exitOnDisconnect)
    }

    @Test
    fun `a forwarded request reaches the server`() {
        withTempDir { dir ->
            val portFile = File(dir, "single_instance.port")
            val received = LinkedBlockingQueue<LaunchRequest>()
            val server =
                assertNotNull(
                    SingleInstanceHelper.startServer(portFile, logger) { received.offer(it) },
                    "server should bind",
                )
            try {
                assertTrue(portFile.exists(), "port file should be written")
                val request = LaunchRequest(autoConnectName = "Alice", key = "kJ&1", exitOnDisconnect = true)

                assertTrue(SingleInstanceHelper.tryDelegateToExisting(portFile, request, logger))
                assertEquals(request, received.poll(5, TimeUnit.SECONDS))
            } finally {
                server.close()
            }
        }
    }

    @Test
    fun `an unreadable port file is discarded`() {
        withTempDir { dir ->
            val portFile = File(dir, "single_instance.port")
            portFile.writeText("not a port")

            assertFalse(SingleInstanceHelper.tryDelegateToExisting(portFile, LaunchRequest(), logger))
            assertFalse(portFile.exists(), "a stale port file should be removed")
        }
    }

    @Test
    fun `an unreachable port file is discarded`() {
        withTempDir { dir ->
            val portFile = File(dir, "single_instance.port")
            val closedPort =
                ServerSocket(0).use { socket ->
                    socket.localPort
                }
            portFile.writeText(closedPort.toString())

            assertFalse(SingleInstanceHelper.tryDelegateToExisting(portFile, LaunchRequest(), logger))
            assertFalse(portFile.exists(), "a port nobody listens on should be removed")
        }
    }

    @Test
    fun `a missing port file means no running instance`() {
        withTempDir { dir ->
            assertFalse(
                SingleInstanceHelper.tryDelegateToExisting(File(dir, "single_instance.port"), LaunchRequest(), logger),
            )
        }
    }

    private fun withTempDir(block: (File) -> Unit) {
        val dir = Files.createTempDirectory("warlock-single-instance").toFile()
        try {
            block(dir)
        } finally {
            dir.deleteRecursively()
        }
    }
}
