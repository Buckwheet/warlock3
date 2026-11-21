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

/** A later Warlock launch, forwarded to the process that already owns the windows. */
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
    val hasLoginTarget: Boolean
        get() = autoConnectName != null || salFile != null || (host != null && port != null && key != null)

    private fun values(): Map<String, String?> =
        mapOf(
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
        )

    fun toPayload(): String =
        values()
            .mapNotNull { (name, value) ->
                value?.let {
                    "$name=${URLEncoder.encode(it, Charsets.UTF_8)}"
                }
            }.joinToString("&")

    companion object {
        /** Null for a blank line; bad numbers read as absent. */
        fun fromPayload(line: String): LaunchRequest? {
            val payload = line.removePrefix("\uFEFF").trim().takeIf { it.isNotEmpty() } ?: return null
            val values =
                payload
                    .split('&')
                    .mapNotNull { part ->
                        val at = part.indexOf('=')
                        if (at <= 0) return@mapNotNull null
                        decode(part.substring(0, at)) to decode(part.substring(at + 1))
                    }.toMap()
            return LaunchRequest(
                values["autoConnectName"],
                values["width"]?.toIntOrNull(),
                values["height"]?.toIntOrNull(),
                values["positionX"]?.toIntOrNull(),
                values["positionY"]?.toIntOrNull(),
                values["host"],
                values["port"]?.toIntOrNull(),
                values["key"],
                values["salFile"],
                values["sgeHost"],
                values["sgePort"]?.toIntOrNull(),
                values["sgeSecure"]?.toBooleanStrictOrNull(),
                values["exitOnDisconnect"]?.toBooleanStrictOrNull() ?: false,
            )
        }

        private fun decode(value: String): String =
            try {
                URLDecoder.decode(value, Charsets.UTF_8)
            } catch (_: IllegalArgumentException) {
                value
            }
    }
}

/** Loopback protocol: the primary listens on an ephemeral port recorded in `single_instance.port`. */
object SingleInstanceHelper {
    private const val HOST = "127.0.0.1"

    /** True only once the running instance acknowledged the launch; a stale port file is deleted. */
    fun tryDelegateToExisting(
        portFile: File,
        request: LaunchRequest,
        logger: Logger,
    ): Boolean {
        if (!portFile.isFile) return false
        val port = runCatching { portFile.readText().trim().toIntOrNull() }.getOrElse { null }
        if (port == null) {
            portFile.delete()
            return false
        }
        return runCatching {
            Socket().use { socket ->
                socket.connect(InetSocketAddress(HOST, port), 2000)
                socket.soTimeout = 3000
                socket
                    .getOutputStream()
                    .bufferedWriter(Charsets.UTF_8)
                    .apply { write(request.toPayload() + "\n") }
                    .flush()
                socket.getInputStream().bufferedReader(Charsets.UTF_8).readLine() == "OK"
            }
        }.getOrElse {
            logger.d(it) { "No Warlock on port $port; becoming the primary" }
            portFile.delete()
            false
        }
    }

    /** Remove [portFile] only if it still names [serverSocket]'s port: a successor may own it by now. */
    fun removePortFile(
        portFile: File,
        serverSocket: ServerSocket,
    ) {
        if (runCatching { portFile.readText().trim() }.getOrNull() == serverSocket.localPort.toString()) portFile.delete()
    }

    /** [onLaunchReceived] returns whether the launch was accepted; only an accepted one gets "OK". */
    fun startServer(
        portFile: File,
        logger: Logger,
        onLaunchReceived: (LaunchRequest) -> Boolean,
    ): ServerSocket? {
        val server =
            runCatching {
                ServerSocket(0, 50, InetAddress.getByName(HOST))
            }.onFailure { logger.e(it) { "Could not start the single-instance listener" } }.getOrNull()
                ?: return null
        runCatching {
            portFile.parentFile?.mkdirs()
            portFile.writeText(server.localPort.toString())
        }.onFailure {
            logger.e(it) { "Could not write ${portFile.absolutePath}" }
            server.close()
            return null
        }
        Runtime.getRuntime().addShutdownHook(Thread { server.close().also { removePortFile(portFile, server) } })
        thread(isDaemon = true, name = "Warlock-SingleInstance-Listener") {
            while (true) {
                val client = runCatching { server.accept() }.getOrElse { break }
                client.use { socket ->
                    runCatching {
                        socket.soTimeout = 3000
                        val line = socket.getInputStream().bufferedReader(Charsets.UTF_8).readLine() ?: return@use
                        val request = LaunchRequest.fromPayload(line) ?: return@use
                        // Before the acknowledgement: the sender exits on "OK" and will not retry.
                        if (onLaunchReceived(request)) {
                            socket
                                .getOutputStream()
                                .bufferedWriter(Charsets.UTF_8)
                                .apply { write("OK\n") }
                                .flush()
                        }
                    }.onFailure { logger.w(it) { "Failed to handle a single-instance launch" } }
                }
            }
        }
        return server
    }
}
