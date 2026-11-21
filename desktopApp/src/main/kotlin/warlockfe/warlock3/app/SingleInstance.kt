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

/** The command line of a later Warlock launch, forwarded to the process that already owns the windows. */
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
    /** True when this launch names something to log in to, rather than just opening a window. */
    val hasLoginTarget: Boolean
        get() = autoConnectName != null || salFile != null || (host != null && port != null && key != null)

    /** Encode the set fields as URL-encoded `key=value` pairs for the loopback handshake. */
    fun toPayload(): String =
        listOf(
            "autoConnectName" to autoConnectName,
            "width" to width?.toString(),
            "height" to height?.toString(),
            "positionX" to positionX?.toString(),
            "positionY" to positionY?.toString(),
            "host" to host,
            "port" to port?.toString(),
            "key" to key,
            "salFile" to salFile,
            "sgeHost" to sgeHost,
            "sgePort" to sgePort?.toString(),
            "sgeSecure" to sgeSecure?.toString(),
            "exitOnDisconnect" to exitOnDisconnect.toString(),
        ).mapNotNull { (name, value) -> value?.let { "$name=${URLEncoder.encode(it, Charsets.UTF_8)}" } }
            .joinToString("&")

    companion object {
        /** Decode a payload written by [toPayload]; null for a blank line, and bad numbers read as absent. */
        fun fromPayload(line: String): LaunchRequest? {
            val payload = line.removePrefix("\uFEFF").trim()
            if (payload.isEmpty()) return null
            val values =
                payload
                    .split('&')
                    .mapNotNull { part ->
                        val at = part.indexOf('=')
                        if (at <= 0) return@mapNotNull null
                        decode(part.substring(0, at)) to decode(part.substring(at + 1))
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

        private fun decode(value: String): String =
            try {
                URLDecoder.decode(value, Charsets.UTF_8)
            } catch (_: IllegalArgumentException) {
                // A hand-edited or truncated port file is not a reason to fail the launch.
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
     * Hand [request] to the process listening on the port in [portFile], returning true only once it
     * has acknowledged it (so the caller can exit knowing the window is coming). A stale or
     * unreadable [portFile] is deleted so the caller can become the primary.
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

    /** Remove [portFile] only if it still names [serverSocket]'s port: a successor may own it by now. */
    fun removePortFile(
        portFile: File,
        serverSocket: ServerSocket,
    ) {
        if (runCatching { portFile.readText().trim() }.getOrNull() == serverSocket.localPort.toString()) {
            portFile.delete()
        }
    }

    /**
     * Listen for launches forwarded by later Warlock processes; [onLaunchReceived] runs on the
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
                removePortFile(portFile, serverSocket)
            },
        )
        thread(isDaemon = true, name = LISTENER_THREAD_NAME) {
            while (!serverSocket.isClosed) {
                val client =
                    try {
                        serverSocket.accept()
                    } catch (e: Exception) {
                        logger.d(e) { "Single-instance listener stopped" }
                        break
                    }
                client.use {
                    try {
                        it.soTimeout = READ_TIMEOUT_MS
                        val line = it.getInputStream().bufferedReader(Charsets.UTF_8).readLine() ?: return@use
                        val request = LaunchRequest.fromPayload(line) ?: return@use
                        // Before the acknowledgement: once "OK" is sent, the other process exits
                        // and will not retry, so the window must already be on its way.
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
