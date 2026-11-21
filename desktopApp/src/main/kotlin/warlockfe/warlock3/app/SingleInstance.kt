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
import java.util.concurrent.ConcurrentHashMap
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
        /** Null for a blank line; bad numbers read as absent. */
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

        private fun decode(value: String) = runCatching { URLDecoder.decode(value, Charsets.UTF_8) }.getOrDefault(value)
    }
}

/** Loopback protocol: the primary listens on an ephemeral port recorded in `single_instance.port`. */
object SingleInstanceHelper {
    private const val HOST = "127.0.0.1"

    // One lock per port-file path in this process. The sibling lock file serializes across
    // processes; this lock keeps two of our own threads from overlapping our own file lock.
    private val pathLocks = ConcurrentHashMap<String, ReentrantLock>()

    /**
     * Run [block] holding both the in-process path lock and the cross-process file lock.
     *
     * Publication and conditional deletion have to be atomic with respect to each other across
     * processes, otherwise a delegate can read an old port, fail to connect, and then delete the
     * endpoint a successor published in the meantime.
     */
    private fun <T> withPortFileLock(
        portFile: File,
        block: () -> T,
    ): T {
        val lock = pathLocks.computeIfAbsent(portFile.absolutePath) { ReentrantLock() }
        lock.lock()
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
                    val fileLock = channel.lock()
                    try {
                        return block()
                    } finally {
                        fileLock.release()
                    }
                }
        } finally {
            lock.unlock()
        }
    }

    private fun readPort(portFile: File): Int? = runCatching { portFile.readText().trim().toInt() }.getOrNull()

    /**
     * True only once the running instance acknowledged the launch; an unreachable endpoint is deleted.
     *
     * [onProbeFailedBeforeCleanup] runs between the failed probe and the cleanup. It exists so a test
     * can replace the endpoint at exactly the moment a successor would publish its own.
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
                    val current = readPort(portFile)
                    // Unreadable or unparseable: no live endpoint, and the file is ours to discard.
                    if (current == null) portFile.delete()
                    current
                }
            }.getOrElse {
                logger.d(it) { "Could not read ${portFile.absolutePath}; becoming the primary" }
                null
            }
        if (port == null) return false
        return runCatching {
            Socket().use { socket ->
                socket.connect(InetSocketAddress(HOST, port), 2000)
                socket.soTimeout = 3000
                val out = socket.getOutputStream().bufferedWriter(Charsets.UTF_8)
                out.write(request.toPayload() + "\n")
                out.flush()
                socket.getInputStream().bufferedReader(Charsets.UTF_8).readLine() == "OK"
            }
        }.getOrElse {
            logger.d(it) { "No Warlock on port $port; becoming the primary" }
            onProbeFailedBeforeCleanup()
            // The file may name a successor by now: delete only the endpoint that failed to answer.
            runCatching {
                withPortFileLock(portFile) {
                    val current = readPort(portFile)
                    if (current == null || current == port) portFile.delete()
                }
            }.onFailure { logger.w(it) { "Could not clean up ${portFile.absolutePath}" } }
            false
        }
    }

    /** Remove [portFile] only if it still names [serverSocket]'s port: a successor may own it by now. */
    fun removePortFile(
        portFile: File,
        serverSocket: ServerSocket,
    ) {
        runCatching {
            withPortFileLock(portFile) {
                if (readPort(portFile) == serverSocket.localPort) portFile.delete()
            }
        }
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
        try {
            withPortFileLock(portFile) { portFile.writeText(server.localPort.toString()) }
        } catch (e: Exception) {
            logger.e(e) { "Could not write ${portFile.absolutePath}" }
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
                            val out = socket.getOutputStream().bufferedWriter(Charsets.UTF_8)
                            out.write("OK\n")
                            out.flush()
                        }
                    }.onFailure { logger.w(it) { "Failed to handle a single-instance launch" } }
                }
            }
        }
        return server
    }
}
