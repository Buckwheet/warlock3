package warlockfe.warlock3.app

import co.touchlab.kermit.Logger
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.ReceiveChannel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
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
        ).mapNotNull { (name, value) -> value?.let { "$name=${URLEncoder.encode(it, Charsets.UTF_8)}" } }.joinToString("&")

    companion object {
        fun fromPayload(line: String): LaunchRequest? {
            val values =
                line.removePrefix("\uFEFF").trim().takeIf { it.isNotEmpty() }?.split('&')?.associate { part ->
                    decode(part.substringBefore('=')) to decode(part.substringAfter('=', ""))
                } ?: return null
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

/** A forwarded launch awaiting the window consumer's decision; its sender may time out first. */
class PendingLaunch internal constructor(
    val request: LaunchRequest,
) {
    internal var claimed = false
    internal var accepted = false
    internal val decision = CompletableDeferred<Boolean>()
}

/**
 * Couples a forwarded launch's acknowledgement with its window registration: the sender waits for
 * the consumer to add the window, and if it gives up first the queued request must not open one.
 * Both settle [PendingLaunch] under [lock], so expiry and registration are one decision.
 */
class LaunchAdmission(
    private val lock: Any = Any(),
    val timeoutMillis: Long = SingleInstanceHelper.DEFAULT_TIMEOUT_MILLIS,
) {
    private var accepting = true
    private val pending = mutableSetOf<PendingLaunch>()
    private val incoming = Channel<PendingLaunch>(Channel.UNLIMITED)

    /** Forwarded launches in arrival order; an expired one arrives claimed and must be skipped. */
    val requests: ReceiveChannel<PendingLaunch> = incoming

    /** True only once the consumer registered the window; false when refused or timed out. */
    fun admit(
        request: LaunchRequest,
        budgetMillis: Long = timeoutMillis,
    ): Boolean {
        if (budgetMillis <= 0) return false
        val launch = PendingLaunch(request)
        synchronized(lock) {
            if (!accepting) return false
            pending.add(launch)
            incoming.trySend(launch)
        }
        return runBlocking { withTimeoutOrNull(budgetMillis) { launch.decision.await() } }
            ?: synchronized(lock) {
                // The consumer may have won the race just as the timeout fired; honour its decision.
                pending.remove(launch)
                if (launch.claimed) launch.accepted else refuse(launch)
            }
    }

    /** Register the window and settle the sender, or report false once this launch has expired. */
    fun accept(
        launch: PendingLaunch,
        register: () -> Unit,
    ): Boolean =
        synchronized(lock) {
            pending.remove(launch)
            when {
                launch.claimed -> {
                    false
                }

                !accepting -> {
                    refuse(launch)
                }

                else -> {
                    register()
                    launch.claimed = true
                    launch.accepted = true
                    launch.decision.complete(true)
                    true
                }
            }
        }

    /** Refuse everything waiting, so a listener blocked in [admit] can be joined. */
    fun refuseAll() {
        synchronized(lock) {
            accepting = false
            pending.forEach { if (!it.claimed) refuse(it) }
            pending.clear()
        }
    }

    private fun refuse(launch: PendingLaunch): Boolean {
        launch.claimed = true
        launch.accepted = false
        launch.decision.complete(false)
        return false
    }
}

/** Loopback protocol: the primary listens on an ephemeral port recorded in `single_instance.port`. */
object SingleInstanceHelper {
    private const val HOST = "127.0.0.1"
    internal const val DEFAULT_TIMEOUT_MILLIS = 2000L

    // One lock per canonical path, so waiting on one port file does not block operations on another.
    private val processLocks = ConcurrentHashMap<String, ReentrantLock>()

    /** Publication and deletion run under both locks, so a successor's endpoint is never deleted. */
    private fun <T> withPortFileLock(
        portFile: File,
        block: () -> T,
    ): T {
        // Lock a sibling: a second channel on portFile throws OverlappingFileLockException.
        val lockFile = File("${portFile.path}.lock")
        val key = runCatching { lockFile.canonicalPath }.getOrDefault(lockFile.absolutePath)
        val processLock = processLocks.computeIfAbsent(key) { ReentrantLock() }
        processLock.lock()
        try {
            portFile.parentFile?.mkdirs()
            FileChannel
                .open(lockFile.toPath(), StandardOpenOption.CREATE, StandardOpenOption.WRITE)
                .use { channel -> channel.lock().use { return block() } }
        } finally {
            processLock.unlock()
        }
    }

    private fun readPort(portFile: File): Int? = runCatching { portFile.readText().trim().toInt() }.getOrNull()

    /**
     * True only once the running instance acknowledged the launch; an endpoint that does not is
     * deleted. [onProbeFailedBeforeCleanup] runs between the failed probe and the cleanup.
     */
    fun tryDelegateToExisting(
        portFile: File,
        request: LaunchRequest,
        logger: Logger,
        replyTimeoutMillis: Long = 3000,
        onProbeFailedBeforeCleanup: () -> Unit = {},
    ): Boolean {
        val deadline = System.currentTimeMillis() + replyTimeoutMillis
        val port =
            runCatching { withPortFileLock(portFile) { readPort(portFile).also { if (it == null) portFile.delete() } } }
                .onFailure { logger.d(it) { "Could not read ${portFile.absolutePath}; becoming the primary" } }
                .getOrNull() ?: return false
        val acknowledged =
            runCatching {
                Socket().use { socket ->
                    socket.connect(InetSocketAddress(HOST, port), remainingMillis(deadline))
                    socket.getOutputStream().bufferedWriter(Charsets.UTF_8).apply {
                        write(request.toPayload() + "&_deadline=$deadline\n")
                        flush()
                    }
                    socket.soTimeout = remainingMillis(deadline)
                    socket.getInputStream().bufferedReader(Charsets.UTF_8).readLine() == "OK"
                }
            }.onFailure { logger.d(it) { "No Warlock on port $port; becoming the primary" } }
                .getOrDefault(false)
        if (acknowledged) return true
        // EOF or anything but "OK" is a stale or departing endpoint: delete it like a dead one.
        onProbeFailedBeforeCleanup()
        removePortFile(portFile, port, logger)
        return false
    }

    private fun remainingMillis(deadline: Long): Int = (deadline - System.currentTimeMillis()).coerceIn(1, Int.MAX_VALUE.toLong()).toInt()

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
        onLaunchReceived: (LaunchRequest, Long) -> Boolean,
    ): SingleInstanceListener? {
        val server =
            runCatching { ServerSocket(0, 50, InetAddress.getByName(HOST)) }
                .onFailure { logger.e(it) { "Could not start the single-instance listener" } }
                .getOrNull() ?: return null
        val written =
            runCatching { withPortFileLock(portFile) { portFile.writeText(server.localPort.toString()) } }
                .onFailure { logger.e(it) { "Could not write ${portFile.absolutePath}" } }
                .isSuccess
        if (!written) {
            server.close()
            return null
        }
        return SingleInstanceListener(server, portFile, logger).start(onLaunchReceived)
    }
}

/** The published endpoint; [close] retires it exactly as the JVM shutdown hook would. */
class SingleInstanceListener internal constructor(
    private val server: ServerSocket,
    private val portFile: File,
    private val logger: Logger,
) : AutoCloseable {
    val localPort: Int = server.localPort

    private val stateLock = Any()
    private val clients = mutableMapOf<Socket, Thread>()
    private var shutdownHook: Thread? = null
    private var listener: Thread? = null

    @Volatile private var closed = false

    internal fun start(onLaunchReceived: (LaunchRequest, Long) -> Boolean): SingleInstanceListener {
        val listener = Thread({ listen(onLaunchReceived) }, "Warlock-SingleInstance-Listener").apply { isDaemon = true }
        val hook = Thread({ close() }, "Warlock-SingleInstance-Shutdown")
        synchronized(stateLock) {
            this.listener = listener
            shutdownHook =
                runCatching {
                    Runtime.getRuntime().addShutdownHook(hook)
                    hook
                }.onFailure { logger.w(it) { "Could not register the single-instance shutdown hook" } }
                    .getOrNull()
        }
        listener.start()
        return this
    }

    override fun close() {
        val hook: Thread?
        val listener: Thread?
        val clients: List<Pair<Socket, Thread>>
        synchronized(stateLock) {
            if (closed) return
            closed = true
            clients = this.clients.toList().also { this.clients.clear() }
            runCatching { server.close() }
            hook = shutdownHook.also { shutdownHook = null }
            listener = this.listener
        }
        val current = Thread.currentThread()
        clients.forEach { (socket, worker) ->
            runCatching { socket.close() }
            if (worker !== current) runCatching { worker.join() }
        }
        // During JVM shutdown this hook is already running and cannot be removed; either way an
        // explicit close must not leave it registered to publish or lock anything later.
        hook?.let { runCatching { Runtime.getRuntime().removeShutdownHook(it) } }
        listener?.takeIf { it !== current }?.join()
        SingleInstanceHelper.removePortFile(portFile, localPort, logger)
    }

    private fun listen(onLaunchReceived: (LaunchRequest, Long) -> Boolean) {
        while (true) {
            val client = runCatching { server.accept() }.getOrElse { break }
            val worker = Thread({ handle(client, onLaunchReceived) }, "Warlock-SingleInstance-Client").apply { isDaemon = true }
            synchronized(stateLock) {
                if (closed) {
                    runCatching { client.close() }
                    return
                }
                clients[client] = worker
                worker.start()
            }
        }
    }

    private fun handle(
        socket: Socket,
        onLaunchReceived: (LaunchRequest, Long) -> Boolean,
    ) {
        try {
            socket.use {
                runCatching {
                    socket.soTimeout = SingleInstanceHelper.DEFAULT_TIMEOUT_MILLIS.toInt()
                    val line = socket.getInputStream().bufferedReader(Charsets.UTF_8).readLine() ?: return@use
                    val request = LaunchRequest.fromPayload(line) ?: return@use
                    val deadline = line.substringAfter("_deadline=", "").substringBefore('&').toLongOrNull()
                    val now = System.currentTimeMillis()
                    val deadlineMillis = deadline ?: now + SingleInstanceHelper.DEFAULT_TIMEOUT_MILLIS
                    val budgetMillis =
                        (deadlineMillis - now - 400L).coerceAtMost(SingleInstanceHelper.DEFAULT_TIMEOUT_MILLIS)
                    if (budgetMillis <= 0) return@use
                    socket.soTimeout = budgetMillis.toInt()
                    // Before the acknowledgement: the sender exits on "OK" and will not retry.
                    if (!onLaunchReceived(request, budgetMillis)) return@use
                    socket.getOutputStream().bufferedWriter(Charsets.UTF_8).apply {
                        write("OK\n")
                        flush()
                    }
                }.onFailure { if (!closed) logger.w(it) { "Failed to handle a single-instance launch" } }
            }
        } finally {
            synchronized(stateLock) { clients.remove(socket) }
        }
    }
}
