package warlockfe.warlock3.app

import co.touchlab.kermit.Logger
import java.io.File
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.URLDecoder
import java.net.URLEncoder
import kotlin.concurrent.thread

/**
 * The command line of a second Warlock launch, forwarded to the process that already owns the
 * windows so it can open one more instead of starting another JVM.
 */
data class LaunchRequest(
    val autoConnectName: String? = null,
    val width: Int? = null,
    val height: Int? = null,
    val positionX: Int? = null,
    val positionY: Int? = null,
    val host: String? = null,
    val port: Int? = null,
    val key: String? = null,
    val salFile: String? = null,
    val sgeHost: String? = null,
    val sgePort: Int? = null,
    val sgeSecure: Boolean? = null,
    val exitOnDisconnect: Boolean = false,
) {
    /** Encode for the loopback handshake: one URL-encoded `key=value` pair per set field. */
    fun toPayload(): String =
        buildList {
            autoConnectName?.let { add("autoConnectName" to it) }
            width?.let { add("width" to it.toString()) }
            height?.let { add("height" to it.toString()) }
            positionX?.let { add("positionX" to it.toString()) }
            positionY?.let { add("positionY" to it.toString()) }
            host?.let { add("host" to it) }
            port?.let { add("port" to it.toString()) }
            key?.let { add("key" to it) }
            salFile?.let { add("salFile" to it) }
            sgeHost?.let { add("sgeHost" to it) }
            sgePort?.let { add("sgePort" to it.toString()) }
            sgeSecure?.let { add("sgeSecure" to it.toString()) }
            add("exitOnDisconnect" to exitOnDisconnect.toString())
        }.joinToString("&") { (name, value) -> "$name=${encode(value)}" }

    companion object {
        /**
         * Decode a payload written by [toPayload]. Returns null for a blank line, and treats an
         * unparseable number as absent rather than failing the whole handshake.
         */
        fun fromPayload(line: String): LaunchRequest? {
            val payload = line.removePrefix("\uFEFF").trim()
            if (payload.isEmpty()) return null
            val values =
                payload
                    .split('&')
                    .mapNotNull { part ->
                        val separator = part.indexOf('=')
                        if (separator <= 0) return@mapNotNull null
                        decode(part.substring(0, separator)) to decode(part.substring(separator + 1))
                    }.toMap()
            return LaunchRequest(
                autoConnectName = values["autoConnectName"],
                width = values["width"]?.toIntOrNull(),
                height = values["height"]?.toIntOrNull(),
                positionX = values["positionX"]?.toIntOrNull(),
                positionY = values["positionY"]?.toIntOrNull(),
                host = values["host"],
                port = values["port"]?.toIntOrNull(),
                key = values["key"],
                salFile = values["salFile"],
                sgeHost = values["sgeHost"],
                sgePort = values["sgePort"]?.toIntOrNull(),
                sgeSecure = values["sgeSecure"]?.toBooleanStrictOrNull(),
                exitOnDisconnect = values["exitOnDisconnect"]?.toBooleanStrictOrNull() ?: false,
            )
        }

        private fun encode(value: String): String = URLEncoder.encode(value, Charsets.UTF_8)

        private fun decode(value: String): String =
            try {
                URLDecoder.decode(value, Charsets.UTF_8)
            } catch (_: IllegalArgumentException) {
                // A hand-edited or truncated port file is not a reason to fail the launch; the
                // affected field stays unusable and the rest still decodes.
                value
            }
    }
}

/**
 * Loopback protocol between Warlock processes: the primary listens on an ephemeral port recorded
 * in `single_instance.port`, and every later launch hands it a [LaunchRequest].
 */
object SingleInstanceHelper {
    private const val HOST = "127.0.0.1"
    private const val CONNECT_TIMEOUT_MS = 2000
    private const val READ_TIMEOUT_MS = 3000
    private const val LISTENER_THREAD_NAME = "Warlock-SingleInstance-Listener"

    /**
     * Hand [request] to the process listening on the port in [portFile]. Returns true only once that
     * process has acknowledged the request, so the caller can exit knowing the window is coming.
     * A stale or unreadable [portFile] is deleted so the caller can become the primary.
     */
    fun tryDelegateToExisting(
        portFile: File,
        request: LaunchRequest,
        logger: Logger,
    ): Boolean {
        if (!portFile.isFile) return false
        val port =
            try {
                portFile.readText().trim().toIntOrNull()
            } catch (e: Exception) {
                logger.w(e) { "Could not read the single-instance port file ${portFile.absolutePath}" }
                null
            }
        if (port == null) {
            portFile.delete()
            return false
        }
        return try {
            Socket().use { socket ->
                socket.connect(InetSocketAddress(HOST, port), CONNECT_TIMEOUT_MS)
                socket.soTimeout = READ_TIMEOUT_MS
                socket.getOutputStream().bufferedWriter(Charsets.UTF_8).apply {
                    write(request.toPayload())
                    write("\n")
                    flush()
                }
                val reply = socket.getInputStream().bufferedReader(Charsets.UTF_8).readLine()
                if (reply == "OK") {
                    true
                } else {
                    logger.w { "Warlock on port $port did not acknowledge the launch (reply: $reply)" }
                    false
                }
            }
        } catch (e: Exception) {
            logger.d(e) { "No Warlock instance listening on port $port; becoming the primary" }
            portFile.delete()
            false
        }
    }

    /**
     * Listen for launches forwarded by later Warlock processes. [onLaunchReceived] runs on the
     * listener thread and must not block. Returns the bound socket, or null if it could not start
     * (in which case launches simply start their own process, as they did before).
     */
    fun startServer(
        portFile: File,
        logger: Logger,
        onLaunchReceived: (LaunchRequest) -> Unit,
    ): ServerSocket? {
        val serverSocket =
            try {
                ServerSocket(0, 50, InetAddress.getByName(HOST))
            } catch (e: Exception) {
                logger.e(e) { "Could not start the single-instance listener" }
                return null
            }
        try {
            portFile.parentFile?.mkdirs()
            portFile.writeText(serverSocket.localPort.toString())
        } catch (e: Exception) {
            logger.e(e) { "Could not write the single-instance port file ${portFile.absolutePath}" }
            serverSocket.close()
            return null
        }
        Runtime.getRuntime().addShutdownHook(
            Thread {
                serverSocket.close()
                portFile.delete()
            },
        )
        thread(isDaemon = true, name = LISTENER_THREAD_NAME) {
            while (!serverSocket.isClosed) {
                val client =
                    try {
                        serverSocket.accept()
                    } catch (e: Exception) {
                        // Closed (at shutdown) or broken; either way there is nothing left to accept.
                        logger.d(e) { "Single-instance listener stopped" }
                        break
                    }
                client.use {
                    try {
                        it.soTimeout = READ_TIMEOUT_MS
                        val line = it.getInputStream().bufferedReader(Charsets.UTF_8).readLine() ?: return@use
                        val request = LaunchRequest.fromPayload(line) ?: return@use
                        // Before the acknowledgement: once "OK" is sent, the other process exits and
                        // will not retry, so the window must already be on its way.
                        onLaunchReceived(request)
                        it.getOutputStream().bufferedWriter(Charsets.UTF_8).apply {
                            write("OK\n")
                            flush()
                        }
                    } catch (e: Exception) {
                        logger.w(e) { "Failed to handle a single-instance launch request" }
                    }
                }
            }
        }
        return serverSocket
    }
}
