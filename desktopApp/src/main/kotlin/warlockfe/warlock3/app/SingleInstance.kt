package warlockfe.warlock3.app

import co.touchlab.kermit.Logger
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.ReceiveChannel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File
import java.io.IOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketTimeoutException
import java.net.URLDecoder
import java.net.URLEncoder
import java.nio.channels.FileChannel
import java.nio.file.StandardOpenOption
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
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
    internal val cutoffMillis: Long,
    internal val id: String? = null,
) {
    internal var claimed = false
    internal var accepted = false
    internal val decision = CompletableDeferred<Boolean>()
}

/** Couples a launch's "OK" with its window registration: both settle under [lock], so an expired request never opens one. */
class LaunchAdmission(
    private val lock: Any = Any(),
    val timeoutMillis: Long = SingleInstanceHelper.DEFAULT_TIMEOUT_MILLIS,
) {
    private var accepting = true
    private val pending = mutableSetOf<PendingLaunch>()
    private val incoming = Channel<PendingLaunch>(Channel.UNLIMITED)

    // A sender that lost its reply asks again with the same id; answer from the decision already
    // made instead of queueing a second launch. Little enough to keep around is plenty.
    private val settled =
        object : LinkedHashMap<String, Boolean>() {
            override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Boolean>) = size > 64
        }

    /** Forwarded launches in arrival order; an expired one arrives claimed and must be skipped. */
    val requests: ReceiveChannel<PendingLaunch> = incoming

    /** True only once the consumer registered the window; false when refused or timed out. */
    fun admit(
        request: LaunchRequest,
        budgetMillis: Long = timeoutMillis,
        id: String? = null,
    ): Boolean {
        if (budgetMillis <= 0) return false
        val launch: PendingLaunch
        synchronized(lock) {
            // A confirmed id already has its answer, even if its consumer is still around.
            if (id != null) settled[id]?.let { return it }
            if (!accepting) return false
            launch =
                (id?.let { wanted -> pending.firstOrNull { it.id == wanted } })
                    ?: PendingLaunch(request, System.currentTimeMillis() + budgetMillis, id).also {
                        pending.add(it)
                        incoming.trySend(it)
                    }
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

                !accepting || System.currentTimeMillis() > launch.cutoffMillis -> {
                    refuse(launch)
                }

                else -> {
                    register()
                    launch.claimed = true
                    launch.accepted = true
                    launch.id?.let { settled[it] = true }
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
        launch.id?.let { settled[it] = false }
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
            return FileChannel
                .open(lockFile.toPath(), StandardOpenOption.CREATE, StandardOpenOption.WRITE)
                .use { channel -> channel.lock().use { block() } }
        } finally {
            processLock.unlock()
        }
    }

    private fun readPort(portFile: File): Int? = runCatching { portFile.readText().trim().toInt() }.getOrNull()

    /** How long a timed-out launch waits for the primary to say whether it registered a window. */
    internal const val CONFIRM_TIMEOUT_MILLIS = 2000L

    private enum class LaunchReply { Acknowledged, Refused, Ambiguous }

    /**
     * One exchange with the running instance. The launch carries an id, so a reply that missed
     * its caller's deadline can be replayed and answered from the primary's own admission.
     */
    private fun sendLaunch(
        port: Int,
        request: LaunchRequest,
        id: String,
        deadline: Long,
    ): LaunchReply {
        val socket = Socket()
        val connected =
            runCatching {
                socket.connect(InetSocketAddress(HOST, port), remainingMillis(deadline))
                socket.getOutputStream().bufferedWriter(Charsets.UTF_8).run {
                    // The id rides on the deadline line: an older primary rejects the line instead
                    // of mistaking it for the payload.
                    write("_deadline=$deadline&id=$id\n${request.toPayload()}\n")
                    flush()
                }
            }.isSuccess
        if (!connected) {
            runCatching { socket.close() }
            // Nothing was delivered: the endpoint is unreachable, which is not an unknown outcome.
            return if (socket.isConnected) LaunchReply.Ambiguous else LaunchReply.Refused
        }
        return try {
            socket.soTimeout = remainingMillis(deadline)
            when (socket.getInputStream().bufferedReader(Charsets.UTF_8).readLine()) {
                "OK" -> LaunchReply.Acknowledged

                // EOF is the handler's own close after refusing: it decided, and said no.
                else -> LaunchReply.Refused
            }
        } catch (e: SocketTimeoutException) {
            LaunchReply.Ambiguous
        } catch (e: IOException) {
            // The request was delivered; only the primary knows whether it opened a window.
            LaunchReply.Ambiguous
        } finally {
            runCatching { socket.close() }
        }
    }

    /** True only once the running instance acknowledged the launch; [onProbeFailedBeforeCleanup] runs before cleanup. */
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
        val id = UUID.randomUUID().toString()
        val first = sendLaunch(port, request, id, deadline)
        if (first == LaunchReply.Acknowledged) return true
        if (first == LaunchReply.Ambiguous) {
            // The request was sent but its reply missed the deadline. The primary may have
            // registered the window already, so ask again with the same id: it answers from its
            // own admission instead of this launch starting a second process.
            val confirmed = sendLaunch(port, request, id, System.currentTimeMillis() + CONFIRM_TIMEOUT_MILLIS)
            if (confirmed == LaunchReply.Acknowledged) return true
            logger.d { "No answer from the Warlock on port $port; becoming the primary" }
        }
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
        onBeginShutdown: () -> Unit = {},
        onLaunchReceived: (LaunchRequest, Long, String?) -> Boolean,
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
        return SingleInstanceListener(server, portFile, logger, onBeginShutdown).start(onLaunchReceived)
    }
}

/** The published endpoint; [close] retires it exactly as the JVM shutdown hook would. */
class SingleInstanceListener internal constructor(
    private val server: ServerSocket,
    private val portFile: File,
    private val logger: Logger,
    private val onBeginShutdown: () -> Unit = {},
) : AutoCloseable {
    val localPort: Int = server.localPort

    private val stateLock = Any()
    private val clients = mutableMapOf<Socket, Thread>()
    private val reading = ConcurrentHashMap.newKeySet<Socket>()
    private var shutdownHook: Thread? = null
    private var listener: Thread? = null
    private var closerThread: Thread? = null
    private val teardown = CountDownLatch(1)

    @Volatile private var closed = false

    internal fun start(onLaunchReceived: (LaunchRequest, Long, String?) -> Boolean): SingleInstanceListener {
        val listener = Thread({ listen(onLaunchReceived) }, "Warlock-SingleInstance-Listener").apply { isDaemon = true }
        val hook = Thread({ close() }, "Warlock-SingleInstance-Shutdown")
        synchronized(stateLock) {
            this.listener = listener
            shutdownHook =
                runCatching { Runtime.getRuntime().addShutdownHook(hook).let { hook } }
                    .onFailure { logger.w(it) { "Could not register the single-instance shutdown hook" } }
                    .getOrNull()
        }
        listener.start()
        return this
    }

    override fun close() {
        val current = Thread.currentThread()
        val closer: Boolean
        var hook: Thread? = null
        var listener: Thread? = null
        var clients: List<Pair<Socket, Thread>> = emptyList()
        var workers: List<Thread> = emptyList()
        synchronized(stateLock) {
            closer = !closed
            if (closer) {
                closed = true
                closerThread = current
                clients = this.clients.toList()
                runCatching { server.close() }
                hook = shutdownHook.also { shutdownHook = null }
                listener = this.listener
            } else {
                workers = this.clients.values.toList()
            }
        }
        if (!closer) {
            // A second caller (the shutdown hook, say) must not report the teardown done while the
            // first one is still waiting for an accepted reply to be flushed.
            // A client worker is joined by the first caller, so it cannot wait for its own join;
            // neither can the closer re-entering from its own shutdown callback.
            if (current !== closerThread && workers.none { it === current }) teardown.await()
            return
        }
        try {
            onBeginShutdown()
            clients.forEach { (socket, worker) ->
                // Only a socket still blocked in read may be hung up: one that already has its
                // admission decision must finish writing "OK" before it is closed.
                if (worker !== current && socket in reading) runCatching { socket.close() }
                if (worker !== current) runCatching { worker.join() }
            }
            // During JVM shutdown this hook is already running and cannot be removed; either way an
            // explicit close must not leave it registered to publish or lock anything later.
            hook?.let { runCatching { Runtime.getRuntime().removeShutdownHook(it) } }
            listener?.takeIf { it !== current }?.join()
            SingleInstanceHelper.removePortFile(portFile, localPort, logger)
        } finally {
            // Everyone else waiting on this teardown can return: the endpoint and its sockets are gone.
            teardown.countDown()
        }
    }

    private fun listen(onLaunchReceived: (LaunchRequest, Long, String?) -> Boolean) {
        while (true) {
            val client = runCatching { server.accept() }.getOrElse { break }
            val worker = Thread({ handle(client, onLaunchReceived) }, "Warlock-SingleInstance-Client").apply { isDaemon = true }
            synchronized(stateLock) {
                if (closed) {
                    runCatching { client.close() }
                    return
                }
                clients[client] = worker
                reading.add(client)
                worker.start()
            }
        }
    }

    private fun handle(
        socket: Socket,
        onLaunchReceived: (LaunchRequest, Long, String?) -> Boolean,
    ) {
        try {
            socket.use {
                runCatching {
                    socket.soTimeout = SingleInstanceHelper.DEFAULT_TIMEOUT_MILLIS.toInt()
                    val reader = socket.getInputStream().bufferedReader(Charsets.UTF_8)
                    // The deadline is its own line, so the payload read below is bounded by it too.
                    // The launch id rides along, so its sender can ask again after a lost reply.
                    val header = reader.readLine()?.removePrefix("_deadline=") ?: return@use
                    val headerFields = header.split('&')
                    val deadline = headerFields.firstOrNull()?.toLongOrNull() ?: return@use
                    val launchId = headerFields.drop(1).firstOrNull { it.startsWith("id=") }?.removePrefix("id=")
                    socket.soTimeout =
                        (deadline - System.currentTimeMillis()).coerceIn(1L, SingleInstanceHelper.DEFAULT_TIMEOUT_MILLIS).toInt()
                    val line = reader.readLine() ?: return@use
                    // The client owns its reply from here, even if teardown starts now.
                    reading.remove(socket)
                    val request = LaunchRequest.fromPayload(line) ?: return@use
                    // Recompute: a slow payload must not outlive the caller's own deadline.
                    val remaining = (deadline - System.currentTimeMillis() - 400L).coerceAtMost(SingleInstanceHelper.DEFAULT_TIMEOUT_MILLIS)
                    if (remaining <= 0) return@use
                    // Before the acknowledgement: the sender exits on "OK" and will not retry.
                    if (!onLaunchReceived(request, remaining, launchId)) return@use
                    socket.getOutputStream().bufferedWriter(Charsets.UTF_8).apply {
                        write("OK\n")
                        flush()
                    }
                }.onFailure { if (!closed) logger.w(it) { "Failed to handle a single-instance launch" } }
            }
        } finally {
            reading.remove(socket)
            synchronized(stateLock) { clients.remove(socket) }
        }
    }
}
