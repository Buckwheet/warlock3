package warlockfe.warlock3.app

import co.touchlab.kermit.Logger
import java.io.File
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.URLDecoder
import java.net.URLEncoder
import java.nio.channels.FileChannel
import java.nio.file.StandardOpenOption
import java.util.concurrent.locks.ReentrantLock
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
    val hasLoginTarget: Boolean get() = autoConnectName != null || salFile != null || (host != null && port != null && key != null)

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
        fun fromPayload(line: String): LaunchRequest? {
            val payload = line.removePrefix("\uFEFF").trim().takeIf { it.isNotEmpty() } ?: return null
            val values =
                payload
                    .split('&')
                    .mapNotNull { part ->
                        val at = part.indexOf('=')
                        if (at <= 0) null else decode(part.take(at)) to decode(part.substring(at + 1))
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

        private fun decode(value: String) = runCatching { URLDecoder.decode(value, Charsets.UTF_8) }.getOrDefault(value)
    }
}

/** Loopback protocol: the primary listens on an ephemeral port recorded in `single_instance.port`. */
object SingleInstanceHelper {
    private const val HOST = "127.0.0.1"

    // Serializes our own threads. The sibling file lock serializes across processes.
    private val processLock = ReentrantLock()

    /**
     * Run [block] under both the in-process and cross-process file locks: publication and deletion
     * must stay atomic, or a delegate can delete the endpoint a successor just published.
     */
    private fun <T> withPortFileLock(
        portFile: File,
        block: () -> T,
    ): T {
        processLock.lock()
        try {
            portFile.parentFile?.mkdirs()
            // Lock a sibling, never portFile itself: opening a second channel on the same file in
            // this process would throw OverlappingFileLockException, and truncating portFile under
            // the lock would race the read that decides whether it may be deleted.
            FileChannel
                .open(
                    File("${portFile.path}.lock").toPath(),
                    StandardOpenOption.CREATE,
                    StandardOpenOption.WRITE,
                ).use { channel ->
                    channel.lock().use { return block() }
                }
        } finally {
            processLock.unlock()
        }
    }

    private fun readPort(portFile: File): Int? = runCatching { portFile.readText().trim().toInt() }.getOrNull()

    /**
     * True only once the running instance acknowledged the launch; an endpoint that does not is
     * deleted. [onProbeFailedBeforeCleanup] runs between the failed probe and the cleanup, so a
     * test can replace the endpoint exactly when a successor would publish its own.
     */
    fun tryDelegateToExisting(
        portFile: File,
        request: LaunchRequest,
        logger: Logger,
        onProbeFailedBeforeCleanup: () -> Unit = {},
    ): Boolean {
        val port =
            runCatching {
                withPortFileLock(portFile) {
                    // Unreadable or unparseable: no live endpoint, and the file is ours to discard.
                    readPort(portFile).also { if (it == null) portFile.delete() }
                }
            }.onFailure { logger.d(it) { "Could not read ${portFile.absolutePath}; becoming the primary" } }
                .getOrNull() ?: return false
        val acknowledged =
            runCatching {
                Socket().use { socket ->
                    socket.connect(InetSocketAddress(HOST, port), 2000)
                    socket.soTimeout = 3000
                    socket.getOutputStream().bufferedWriter(Charsets.UTF_8).apply {
                        write(request.toPayload() + "\n")
                        flush()
                    }
                    socket.getInputStream().bufferedReader(Charsets.UTF_8).readLine() == "OK"
                }
            }.onFailure { logger.d(it) { "No Warlock on port $port; becoming the primary" } }
                .getOrDefault(false)
        if (acknowledged) return true
        // EOF or anything but "OK" means a stale or departing endpoint: delete it like a dead one.
        onProbeFailedBeforeCleanup()
        removePortFile(portFile, port, logger)
        return false
    }

    /** Remove [portFile] only while it still names [port]: a successor may own it by now. */
    fun removePortFile(
        portFile: File,
        port: Int,
        logger: Logger,
    ) {
        runCatching {
            withPortFileLock(portFile) {
                // Unreadable means nobody can be serving from it, so it is ours to discard.
                if (readPort(portFile)?.let { it == port } != false) portFile.delete()
            }
        }.onFailure { logger.w(it) { "Could not clean up ${portFile.absolutePath}" } }
    }

    /** [onLaunchReceived] returns whether the launch was accepted; only an accepted one gets "OK". */
    fun startServer(
        portFile: File,
        logger: Logger,
        onLaunchReceived: (LaunchRequest) -> Boolean,
    ): ServerSocket? {
        val server =
            runCatching { ServerSocket(0, 50, InetAddress.getByName(HOST)) }
                .onFailure { logger.e(it) { "Could not start the single-instance listener" } }
                .getOrNull() ?: return null
        runCatching { withPortFileLock(portFile) { portFile.writeText(server.localPort.toString()) } }
            .onFailure {
                logger.e(it) { "Could not write ${portFile.absolutePath}" }
                server.close()
                return null
            }
        Runtime.getRuntime().addShutdownHook(Thread { server.close().also { removePortFile(portFile, server.localPort, logger) } })
        thread(isDaemon = true, name = "Warlock-SingleInstance-Listener") {
            while (true) {
                val client = runCatching { server.accept() }.getOrElse { break }
                client.use { socket ->
                    runCatching {
                        socket.soTimeout = 3000
                        val request =
                            socket
                                .getInputStream()
                                .bufferedReader(Charsets.UTF_8)
                                .readLine()
                                ?.let(LaunchRequest::fromPayload) ?: return@use
                        // Before the acknowledgement: the sender exits on "OK" and will not retry.
                        if (onLaunchReceived(request)) {
                            socket.getOutputStream().bufferedWriter(Charsets.UTF_8).apply {
                                write("OK\n")
                                flush()
                            }
                        }
                    }.onFailure { logger.w(it) { "Failed to handle a single-instance launch" } }
                }
            }
        }
        return server
    }
}
