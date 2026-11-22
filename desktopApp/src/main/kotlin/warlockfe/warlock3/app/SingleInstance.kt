package warlockfe.warlock3.app

import co.touchlab.kermit.Logger
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.channels.Channel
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
import kotlin.concurrent.withLock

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

    /** The fields in constructor order, each URL-encoded so no value can contain the separator. */
    fun toPayload(): String =
        listOf(
            autoConnectName,
            width,
            height,
            positionX,
            positionY,
            host,
            port,
            key,
            salFile,
            sgeHost,
            sgePort,
            sgeSecure,
            exitOnDisconnect,
        ).joinToString("|") { value -> value?.let { URLEncoder.encode(it.toString(), Charsets.UTF_8) } ?: "" }

    companion object {
        private const val FIELD_COUNT = 13

        fun fromPayload(line: String): LaunchRequest? {
            val fields =
                line
                    .removePrefix("\uFEFF")
                    .trim()
                    .takeIf { it.isNotEmpty() }
                    ?.split('|') ?: return null
            if (fields.size != FIELD_COUNT) return null

            fun text(index: Int) = decode(fields[index]).takeIf { it.isNotEmpty() }
            return LaunchRequest(
                autoConnectName = text(0),
                width = text(1)?.toIntOrNull(),
                height = text(2)?.toIntOrNull(),
                positionX = text(3)?.toIntOrNull(),
                positionY = text(4)?.toIntOrNull(),
                host = text(5),
                port = text(6)?.toIntOrNull(),
                key = text(7),
                salFile = text(8),
                sgeHost = text(9),
                sgePort = text(10)?.toIntOrNull(),
                sgeSecure = text(11)?.toBooleanStrictOrNull(),
                exitOnDisconnect = text(12)?.toBooleanStrictOrNull() ?: false,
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
    /** Null until registration or refusal settles it; only read and written under the admission lock. */
    internal var outcome: Boolean? = null
    internal val decision = CompletableDeferred<Boolean>()
}

/** Couples a launch's "OK" with its window registration: both settle under [lock], so an expired request never opens one. */
class LaunchAdmission(
    private val lock: Any = Any(),
    val timeoutMillis: Long = SingleInstanceHelper.DEFAULT_TIMEOUT_MILLIS,
) {
    private var accepting = true
    private val pending = mutableSetOf<PendingLaunch>()
    private val settled = mutableMapOf<String, Boolean>()

    val requests = Channel<PendingLaunch>(Channel.UNLIMITED)

    /** Queue [request] for the consumer, settling it no later than the absolute epoch [cutoffMillis]:
     * waiting for the lock counts against the deadline, so a launch whose sender fell back is refused. */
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
            requests.trySend(launch)
        }
        val remaining = cutoffMillis - System.currentTimeMillis()
        return runBlocking { withTimeoutOrNull(remaining) { launch.decision.await() } }
            ?: synchronized(lock) {
                // The consumer may have won the race just as the timeout fired; honour its decision.
                pending.remove(launch)
                launch.outcome ?: refuse(launch)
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
            if (launch.outcome != null) return@synchronized false
            if (!accepting || System.currentTimeMillis() > launch.cutoffMillis) return@synchronized refuse(launch)
            register()
            launch.outcome = true
            launch.id?.let { settled[it] = true }
            launch.decision.complete(true)
            true
        }

    fun refuseAll() {
        synchronized(lock) {
            accepting = false
            pending.forEach { if (it.outcome == null) refuse(it) }
            pending.clear()
        }
    }

    private fun refuse(launch: PendingLaunch): Boolean {
        launch.outcome = false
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
        return processLocks.computeIfAbsent(key) { ReentrantLock() }.withLock {
            portFile.parentFile?.mkdirs()
            FileChannel
                .open(lockFile.toPath(), StandardOpenOption.CREATE, StandardOpenOption.WRITE)
                .use { channel -> channel.lock().use { block() } }
        }
    }

    private fun readPort(portFile: File): Int? = runCatching { portFile.readText().trim().toInt() }.getOrNull()?.takeIf { it in 1..65535 }

    private enum class Reply { Ok, No, Pending, Ambiguous, Unreachable }

    private fun exchange(
        port: Int,
        request: String,
        timeoutMillis: Int,
        unknownAsAmbiguous: Boolean = false,
    ): Reply =
        Socket().use { socket ->
            try {
                socket.connect(InetSocketAddress(HOST, port), timeoutMillis)
                socket.getOutputStream().write("$request\n".toByteArray(Charsets.UTF_8))
                socket.getOutputStream().flush()
                socket.soTimeout = timeoutMillis
                val reader = socket.getInputStream().bufferedReader(Charsets.UTF_8)
                // Only a complete frame is a decision: EOF, with or without a partial line, is not one.
                val frame = StringBuilder()
                while (true) {
                    val next = reader.read()
                    if (next == -1) return@use Reply.Ambiguous
                    if (next == '\n'.code) break
                    frame.append(next.toChar())
                }
                when (frame.toString()) {
                    "OK" -> Reply.Ok

                    "NO" -> Reply.No

                    "PENDING" -> Reply.Pending

                    // A complete line that is not our protocol proves "not the primary" on the
                    // initial probe, but a confirmation query may precede the primary's decision:
                    // there, an unknown frame says nothing about whether the window was registered.
                    else -> if (unknownAsAmbiguous) Reply.Ambiguous else Reply.No
                }
            } catch (e: ConnectException) {
                Reply.Unreachable
            } catch (e: IOException) {
                // A timeout, before or after connect, proves nothing about the listener's decision.
                Reply.Ambiguous
            }
        }

    private fun delegateToPort(
        port: Int,
        request: LaunchRequest,
        deadline: Long,
    ): Boolean {
        val id = UUID.randomUUID().toString()
        val timeout = (deadline - System.currentTimeMillis()).coerceIn(1, Int.MAX_VALUE.toLong()).toInt()
        val reply = exchange(port, "_deadline=$deadline&id=$id\n${request.toPayload()}", timeout)
        if (reply == Reply.Ok) return true
        if (reply != Reply.Ambiguous) return false
        // Only an explicit decision or a refused connection ends confirmation: EOF, a truncated reply or
        // a timeout may be a live primary still working on the launch, and falling back would duplicate it.
        while (true) {
            when (exchange(port, "_query=$id&deadline=$deadline", QUERY_TIMEOUT_MILLIS, unknownAsAmbiguous = true)) {
                Reply.Ok -> return true
                Reply.No, Reply.Unreachable -> return false
                Reply.Pending, Reply.Ambiguous -> Thread.sleep(50)
            }
        }
    }

    /**
     * Become the primary instance (publishing a fresh endpoint) or delegate to the instance that
     * already owns [portFile], returning null when the launch was forwarded. Probing and publishing
     * share one lock, so two cold starts cannot both see an empty endpoint and initialize separately.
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
            // Probe outside the lock: a slow or blocked primary must not hold publication.
            if (tryDelegateToExisting(portFile, request, logger, replyTimeoutMillis)) return null
            val primary =
                withPortFileLock(portFile) {
                    // The endpoint file is the claim: bind and publish before releasing the lock. A
                    // successor that published while this launch probed is left for the next pass.
                    if (readPort(portFile) != null) return@withPortFileLock null
                    val server =
                        runCatching { ServerSocket(0, 50, InetAddress.getByName(HOST)) }
                            .onFailure { logger.e(it) { "Could not start the single-instance listener" } }
                            .getOrNull() ?: throw IOException("Could not start the single-instance listener")
                    runCatching { portFile.writeText(server.localPort.toString()) }
                        .onFailure {
                            logger.e(it) { "Could not write ${portFile.absolutePath}" }
                            server.close()
                        }.getOrThrow()
                    SingleInstanceListener(server, portFile, logger, onLaunchReceived, onQuery, onBeginShutdown).start()
                }
            if (primary != null) return primary
        }
    }

    fun tryDelegateToExisting(
        portFile: File,
        request: LaunchRequest,
        logger: Logger,
        replyTimeoutMillis: Long = DEFAULT_TIMEOUT_MILLIS,
        onProbeFailedBeforeCleanup: () -> Unit = {},
    ): Boolean {
        val port = withPortFileLock(portFile) { readPort(portFile).also { if (it == null) portFile.delete() } } ?: return false
        val delegated = delegateToPort(port, request, System.currentTimeMillis() + replyTimeoutMillis)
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
                        val cutoff = parts.getOrNull(1)?.removePrefix("deadline=")?.toLongOrNull()
                        // Observe expiry before reading the decision: past its cutoff the admission
                        // registers nothing (accept() checks the same cutoff under the same lock), so a
                        // null read is definitive, not a snapshot taken before a registration.
                        val expired = cutoff == null || System.currentTimeMillis() > cutoff
                        val status = onQuery(parts.first().trim())
                        val answer =
                            if (status != null) {
                                (if (status) "OK" else "NO")
                            } else if (expired) {
                                "NO"
                            } else {
                                "PENDING"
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
                    // One absolute cutoff for admission too: a slow payload or a stalled worker must not
                    // register a window after that sender has fallen back.
                    val admitCutoff =
                        minOf(deadline - 400L, System.currentTimeMillis() + SingleInstanceHelper.DEFAULT_TIMEOUT_MILLIS)
                    // A parsed launch this listener will not take answers "NO", not EOF, so the sender
                    // can tell a refusal from a reply it never received. Admission precedes the "OK"
                    // because the sender exits on it and will not retry.
                    val admitted =
                        admitCutoff > System.currentTimeMillis() && onLaunchReceived(request, admitCutoff, launchId)
                    reply(socket, if (admitted) "OK" else "NO")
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
        socket.getOutputStream().write("$text\n".toByteArray(Charsets.UTF_8))
        socket.getOutputStream().flush()
    }
}
