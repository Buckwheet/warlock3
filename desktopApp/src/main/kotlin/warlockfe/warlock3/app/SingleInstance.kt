package warlockfe.warlock3.app

import co.touchlab.kermit.Logger
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.ReceiveChannel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File
import java.io.IOException
import java.net.ConnectException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.URLDecoder
import java.net.URLEncoder
import java.nio.channels.FileChannel
import java.nio.file.StandardOpenOption
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.locks.ReentrantLock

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
            "width" to width,
            "height" to height,
            "positionX" to positionX,
            "positionY" to positionY,
            "host" to host,
            "port" to port,
            "key" to key,
            "salFile" to salFile,
            "sgeHost" to sgeHost,
            "sgePort" to sgePort,
            "sgeSecure" to sgeSecure,
            "exitOnDisconnect" to exitOnDisconnect,
        ).mapNotNull { (name, value) ->
            value?.let { "$name=${URLEncoder.encode(it.toString(), Charsets.UTF_8)}" }
        }.joinToString("&")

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
    private val settled = mutableMapOf<String, Boolean>()

    val requests: ReceiveChannel<PendingLaunch> = incoming

    /**
     * Queue [request] for the consumer, settling it no later than the absolute epoch [cutoffMillis].
     *
     * The cutoff is absolute rather than a budget so time spent waiting for this lock counts against
     * the caller's deadline: a launch whose sender already fell back is refused here and never opens
     * a window later.
     */
    fun admit(
        request: LaunchRequest,
        cutoffMillis: Long = System.currentTimeMillis() + timeoutMillis,
        id: String? = null,
    ): Boolean {
        val launch: PendingLaunch
        synchronized(lock) {
            if (!accepting || System.currentTimeMillis() > cutoffMillis) {
                id?.let { settled[it] = false }
                return false
            }
            launch = PendingLaunch(request, cutoffMillis, id)
            pending.add(launch)
            incoming.trySend(launch)
        }
        val remaining = cutoffMillis - System.currentTimeMillis()
        return if (remaining <= 0) {
            synchronized(lock) {
                pending.remove(launch)
                if (launch.claimed) launch.accepted else refuse(launch)
            }
        } else {
            runBlocking { withTimeoutOrNull(remaining) { launch.decision.await() } }
                ?: synchronized(lock) {
                    // The consumer may have won the race just as the timeout fired; honour its decision.
                    pending.remove(launch)
                    if (launch.claimed) launch.accepted else refuse(launch)
                }
        }
    }

    /** The answer already given for [id], or null while it is still undecided. Read-only. */
    fun statusOf(id: String): Boolean? = synchronized(lock) { settled[id] }

    /** Register the window and settle the sender, or report false once this launch has expired. */
    fun accept(
        launch: PendingLaunch,
        register: () -> Unit,
    ): Boolean =
        synchronized(lock) {
            pending.remove(launch)
            if (launch.claimed) return@synchronized false
            if (!accepting || System.currentTimeMillis() > launch.cutoffMillis) return@synchronized refuse(launch)
            register()
            launch.claimed = true
            launch.accepted = true
            launch.id?.let { settled[it] = true }
            launch.decision.complete(true)
            true
        }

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

object SingleInstanceHelper {
    private const val HOST = "127.0.0.1"
    internal const val DEFAULT_TIMEOUT_MILLIS = 5000L
    private const val QUERY_TIMEOUT_MILLIS = 500
    private val processLocks = ConcurrentHashMap<String, ReentrantLock>()

    /** Publication and deletion run under both locks, so a successor's endpoint is never deleted. */
    private fun <T> withPortFileLock(
        portFile: File,
        block: () -> T,
    ): T {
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

    private fun readPort(portFile: File): Int? = runCatching { portFile.readText().trim().toInt() }.getOrNull()?.takeIf { it in 1..65535 }

    private fun remainingMillis(deadline: Long): Int = (deadline - System.currentTimeMillis()).coerceIn(1, Int.MAX_VALUE.toLong()).toInt()

    private enum class Reply { Ok, No, Pending, Ambiguous, Unreachable }

    private fun exchange(
        port: Int,
        request: String,
        timeoutMillis: Int,
    ): Reply {
        val socket = Socket()
        return try {
            socket.connect(InetSocketAddress(HOST, port), timeoutMillis)
            socket.getOutputStream().bufferedWriter(Charsets.UTF_8).run {
                write("$request\n")
                flush()
            }
            socket.soTimeout = timeoutMillis
            when (socket.getInputStream().bufferedReader(Charsets.UTF_8).readLine()) {
                "OK" -> Reply.Ok

                "NO" -> Reply.No

                "PENDING" -> Reply.Pending

                // EOF or a half-written reply: the listener may still hold the decision.
                null -> Reply.Ambiguous

                // A complete line that is not our protocol is a definitive "not the primary".
                else -> Reply.No
            }
        } catch (e: ConnectException) {
            Reply.Unreachable
        } catch (e: IOException) {
            // A timeout, before or after connect, proves nothing about the listener's decision.
            Reply.Ambiguous
        } finally {
            runCatching { socket.close() }
        }
    }

    private fun confirmLaunch(
        port: Int,
        id: String,
        cutoffMillis: Long,
    ): Boolean {
        // Only an explicit decision or a refused connection ends confirmation. EOF, a truncated
        // reply, or a timeout may all be a live primary that is still working on the launch, and
        // falling back then would start a duplicate process for a window already on screen.
        while (true) {
            when (exchange(port, "_query=$id&deadline=$cutoffMillis", QUERY_TIMEOUT_MILLIS)) {
                Reply.Ok -> return true
                Reply.No, Reply.Unreachable -> return false
                Reply.Pending, Reply.Ambiguous -> Thread.sleep(50)
            }
        }
    }

    private fun delegateToPort(
        port: Int,
        request: LaunchRequest,
        deadline: Long,
    ): Boolean {
        val id = UUID.randomUUID().toString()
        val reply = exchange(port, "_deadline=$deadline&id=$id\n${request.toPayload()}", remainingMillis(deadline))
        return reply == Reply.Ok || (reply == Reply.Ambiguous && confirmLaunch(port, id, deadline))
    }

    private sealed interface EndpointClaim {
        class Primary(
            val listener: SingleInstanceListener,
        ) : EndpointClaim

        class Published(
            val port: Int,
        ) : EndpointClaim
    }

    /**
     * Become the primary instance (publishing a fresh endpoint) or delegate to the instance that
     * already owns [portFile], returning null when the launch was forwarded.
     *
     * Claiming ownership and publisher registration happen under one cross-process lock, so two
     * simultaneous cold starts cannot both see an empty endpoint file and initialize separately:
     * the first publishes its port and listener, and the second reads it and delegates.
     */
    fun acquireOrDelegate(
        portFile: File,
        logger: Logger,
        request: LaunchRequest,
        replyTimeoutMillis: Long = DEFAULT_TIMEOUT_MILLIS,
        onBeginShutdown: () -> Unit = {},
        onQuery: (String) -> Boolean? = { false },
        onLaunchReceived: (LaunchRequest, Long, String?) -> Boolean,
    ): SingleInstanceListener? {
        while (true) {
            val claim =
                withPortFileLock(portFile) {
                    // The endpoint file is the claim: a missing/invalid port means nobody owns it yet,
                    // so bind and publish before releasing the lock, not after.
                    val port = readPort(portFile)
                    if (port != null) {
                        EndpointClaim.Published(port)
                    } else {
                        val listener =
                            bindAndPublish(portFile, logger, onBeginShutdown, onQuery, onLaunchReceived)
                                ?: throw IOException("Could not publish ${portFile.absolutePath}")
                        EndpointClaim.Primary(listener)
                    }
                }
            when (claim) {
                is EndpointClaim.Primary -> {
                    return claim.listener
                }

                is EndpointClaim.Published -> {
                    // Probe outside the lock: a slow or blocked primary must not hold publication.
                    val deadline = System.currentTimeMillis() + replyTimeoutMillis
                    if (delegateToPort(claim.port, request, deadline)) return null
                    // Dead or refused: retire that endpoint (unless a successor replaced it) and retry.
                    removePortFile(portFile, claim.port, logger)
                }
            }
        }
    }

    fun tryDelegateToExisting(
        portFile: File,
        request: LaunchRequest,
        logger: Logger,
        replyTimeoutMillis: Long = DEFAULT_TIMEOUT_MILLIS,
        onProbeFailedBeforeCleanup: () -> Unit = {},
    ): Boolean {
        val deadline = System.currentTimeMillis() + replyTimeoutMillis
        val port =
            runCatching { withPortFileLock(portFile) { readPort(portFile).also { if (it == null) portFile.delete() } } }
                .onFailure { logger.d(it) { "Could not read ${portFile.absolutePath}; becoming the primary" } }
                .getOrNull() ?: return false
        val delegated = delegateToPort(port, request, deadline)
        if (!delegated) {
            onProbeFailedBeforeCleanup()
            removePortFile(portFile, port, logger)
        }
        return delegated
    }

    fun removePortFile(
        portFile: File,
        port: Int,
        logger: Logger,
    ) {
        runCatching {
            withPortFileLock(portFile) {
                if (readPort(portFile)?.let { it == port } != false) portFile.delete()
            }
        }.onFailure { logger.w(it) { "Could not clean up ${portFile.absolutePath}" } }
    }

    private fun bindAndPublish(
        portFile: File,
        logger: Logger,
        onBeginShutdown: () -> Unit,
        onQuery: (String) -> Boolean?,
        onLaunchReceived: (LaunchRequest, Long, String?) -> Boolean,
    ): SingleInstanceListener? {
        val server =
            runCatching { ServerSocket(0, 50, InetAddress.getByName(HOST)) }
                .onFailure { logger.e(it) { "Could not start the single-instance listener" } }
                .getOrNull() ?: return null
        val written =
            runCatching { portFile.writeText(server.localPort.toString()) }
                .onFailure { logger.e(it) { "Could not write ${portFile.absolutePath}" } }
                .isSuccess
        if (!written) {
            server.close()
            return null
        }
        return SingleInstanceListener(server, portFile, logger, onLaunchReceived, onQuery, onBeginShutdown).start()
    }

    fun startServer(
        portFile: File,
        logger: Logger,
        onBeginShutdown: () -> Unit = {},
        onQuery: (String) -> Boolean? = { false },
        onLaunchReceived: (LaunchRequest, Long, String?) -> Boolean,
    ): SingleInstanceListener? =
        withPortFileLock(portFile) {
            bindAndPublish(portFile, logger, onBeginShutdown, onQuery, onLaunchReceived)
        }
}

class SingleInstanceListener internal constructor(
    private val server: ServerSocket,
    private val portFile: File,
    private val logger: Logger,
    private val onLaunchReceived: (LaunchRequest, Long, String?) -> Boolean,
    private val onQuery: (String) -> Boolean?,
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

    @Volatile internal var afterPayloadRead: (() -> Unit)? = null

    @Volatile private var closed = false

    internal fun start(): SingleInstanceListener {
        val listener = Thread({ listen() }, "Warlock-SingleInstance-Listener").apply { isDaemon = true }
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
        var abort: List<Pair<Socket, Thread>> = emptyList()
        var hook: Thread? = null
        var listener: Thread? = null
        val workers: List<Thread>
        val closer =
            synchronized(stateLock) {
                workers = clients.values.toList()
                if (closed) return@synchronized false
                closed = true
                closerThread = current
                // Leaving `reading` and shutdown's claim on it are one step; committed sockets reply.
                abort = clients.filterKeys { reading.remove(it) }.toList()
                runCatching { server.close() }
                hook = shutdownHook.also { shutdownHook = null }
                listener = this.listener
                true
            }
        if (!closer) {
            // A second caller must not report teardown done while a reply is still being flushed.
            if (current !== closerThread && workers.none { it === current }) teardown.await()
            return
        }
        try {
            onBeginShutdown()
            abort.forEach { (socket, worker) -> if (worker !== current) runCatching { socket.close() } }
            workers.forEach { if (it !== current) runCatching { it.join() } }
            // An explicit close must not leave the hook registered to publish or lock anything later.
            hook?.let { runCatching { Runtime.getRuntime().removeShutdownHook(it) } }
            listener?.takeIf { it !== current }?.join()
            SingleInstanceHelper.removePortFile(portFile, localPort, logger)
        } finally {
            teardown.countDown()
        }
    }

    private fun listen() {
        while (true) {
            val client = runCatching { server.accept() }.getOrElse { break }
            val worker = Thread({ handle(client) }, "Warlock-SingleInstance-Client").apply { isDaemon = true }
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

    private fun handle(socket: Socket) {
        try {
            socket.use {
                runCatching {
                    socket.soTimeout = SingleInstanceHelper.DEFAULT_TIMEOUT_MILLIS.toInt()
                    val reader = socket.getInputStream().bufferedReader(Charsets.UTF_8)
                    val first = reader.readLine() ?: return@use
                    // Read-only: answers from the admission already made, never queues a launch.
                    if (first.startsWith("_query=")) {
                        if (!claim(socket)) return@use
                        val parts = first.removePrefix("_query=").split('&')
                        val status = onQuery(parts.first().trim())
                        val cutoff = parts.getOrNull(1)?.removePrefix("deadline=")?.toLongOrNull()
                        // An id this instance no longer admits gets a definitive "NO": polling until
                        // the cutoff is what keeps a live primary from being mistaken for a dead one.
                        val answer =
                            when {
                                status != null -> if (status) "OK" else "NO"
                                cutoff == null || System.currentTimeMillis() > cutoff -> "NO"
                                else -> "PENDING"
                            }
                        reply(socket, answer)
                        return@use
                    }
                    val header = first.removePrefix("_deadline=").split('&')
                    val deadline = header.firstOrNull()?.toLongOrNull() ?: return@use
                    val launchId = header.drop(1).firstOrNull { it.startsWith("id=") }?.removePrefix("id=")
                    socket.soTimeout =
                        (deadline - System.currentTimeMillis()).coerceIn(1L, SingleInstanceHelper.DEFAULT_TIMEOUT_MILLIS).toInt()
                    val line = reader.readLine() ?: return@use
                    afterPayloadRead?.invoke()
                    // Teardown either already claimed this socket or must leave its reply alone.
                    if (!claim(socket)) return@use
                    val request = LaunchRequest.fromPayload(line) ?: return@use
                    // One absolute cutoff for admission too: a slow payload or a worker stalled before
                    // admission must not outlive the caller's own deadline and register a window after
                    // the sender already started its own process.
                    val admitCutoff =
                        minOf(deadline - 400L, System.currentTimeMillis() + SingleInstanceHelper.DEFAULT_TIMEOUT_MILLIS)
                    if (admitCutoff <= System.currentTimeMillis()) {
                        // A parsed launch this listener will not take: answer "NO", not EOF, so the
                        // sender can tell a refusal from a reply it simply did not receive.
                        reply(socket, "NO")
                        return@use
                    }
                    // Before the acknowledgement: the sender exits on "OK" and will not retry.
                    if (!onLaunchReceived(request, admitCutoff, launchId)) {
                        reply(socket, "NO")
                        return@use
                    }
                    reply(socket, "OK")
                }.onFailure { if (!closed) logger.w(it) { "Failed to handle a single-instance launch" } }
            }
        } finally {
            reading.remove(socket)
            synchronized(stateLock) { clients.remove(socket) }
        }
    }

    private fun claim(socket: Socket): Boolean = synchronized(stateLock) { !closed && reading.remove(socket) }

    private fun reply(
        socket: Socket,
        text: String,
    ) {
        socket.getOutputStream().bufferedWriter(Charsets.UTF_8).apply {
            write("$text\n")
            flush()
        }
    }
}
