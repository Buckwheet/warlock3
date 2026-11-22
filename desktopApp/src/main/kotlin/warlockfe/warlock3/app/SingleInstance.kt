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

    private enum class Reply { Ok, Refused, Pending, Ambiguous, Stale, Unreachable }

    /** What an attempt to hand this launch to the published endpoint proved. */
    private enum class Delegation { Delegated, Refused, Absent }

    /** One socket exchange, bounded by the single absolute epoch [deadline] across connect and every
     * byte of the reply: a reply trickled in pieces cannot extend the caller's wait. */
    private fun exchange(
        port: Int,
        request: String,
        deadline: Long,
        unknownAsAmbiguous: Boolean = false,
    ): Reply =
        Socket().use { socket ->
            try {
                val connectBudget = deadline - System.currentTimeMillis()
                if (connectBudget <= 0) return@use Reply.Ambiguous
                socket.connect(InetSocketAddress(HOST, port), connectBudget.coerceAtMost(Int.MAX_VALUE.toLong()).toInt())
                socket.getOutputStream().write("$request\n".toByteArray(Charsets.UTF_8))
                socket.getOutputStream().flush()
                val input = socket.getInputStream()
                // Only a complete frame is a decision: EOF, with or without a partial line, is not one.
                val frame = StringBuilder()
                while (true) {
                    val remaining = deadline - System.currentTimeMillis()
                    if (remaining <= 0) return@use Reply.Ambiguous
                    socket.soTimeout = remaining.coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
                    val next = input.read()
                    if (next == -1) return@use Reply.Ambiguous
                    if (next == '\n'.code) break
                    frame.append(next.toChar())
                }
                when (frame.toString()) {
                    "OK" -> Reply.Ok

                    // A live listener refused this launch; that says nothing about its endpoint.
                    "NO" -> Reply.Refused

                    "PENDING" -> Reply.Pending

                    // On the initial probe an unknown line proves "not the primary"; a confirmation
                    // may precede the primary's decision, where it proves nothing.
                    else -> if (unknownAsAmbiguous) Reply.Ambiguous else Reply.Stale
                }
            } catch (e: IOException) {
                // A refused connection ends confirmation; a timeout proves nothing about the decision.
                if (e is ConnectException) Reply.Unreachable else Reply.Ambiguous
            }
        }

    private fun delegateToPort(
        port: Int,
        request: LaunchRequest,
        deadline: Long,
    ): Delegation {
        val id = UUID.randomUUID().toString()
        when (exchange(port, "_deadline=$deadline&id=$id\n${request.toPayload()}", deadline)) {
            Reply.Ok -> return Delegation.Delegated

            Reply.Refused -> return Delegation.Refused

            Reply.Stale, Reply.Unreachable -> return Delegation.Absent

            // Missing the initial reply's deadline is not a decision: confirm before falling back.
            Reply.Pending, Reply.Ambiguous -> Unit
        }
        // Only an explicit decision or a refused connection ends confirmation: anything else may be a
        // live primary still working on the launch, and falling back would duplicate it.
        while (true) {
            val query =
                exchange(
                    port,
                    "_query=$id&deadline=$deadline",
                    System.currentTimeMillis() + QUERY_TIMEOUT_MILLIS,
                    unknownAsAmbiguous = true,
                )
            when (query) {
                Reply.Ok -> return Delegation.Delegated
                Reply.Refused -> return Delegation.Refused
                Reply.Unreachable -> return Delegation.Absent
                Reply.Pending, Reply.Ambiguous, Reply.Stale -> Thread.sleep(50)
            }
        }
    }

    private fun delegateToExisting(
        portFile: File,
        request: LaunchRequest,
        logger: Logger,
        replyTimeoutMillis: Long,
        onProbeFailedBeforeCleanup: () -> Unit,
    ): Delegation {
        val port =
            withPortFileLock(portFile) { readPort(portFile).also { if (it == null) portFile.delete() } }
                ?: return Delegation.Absent
        val outcome = delegateToPort(port, request, System.currentTimeMillis() + replyTimeoutMillis)
        if (outcome != Delegation.Absent) return outcome
        // Only an endpoint that proved stale is retired here; a refusal belongs to a live primary.
        onProbeFailedBeforeCleanup()
        removePortFile(portFile, port, logger)
        return Delegation.Absent
    }

    /** Become the primary, or delegate to the owner of [portFile] and return null. Probing and
     * publishing share one lock, so two cold starts cannot initialize separately. A live primary
     * that refuses this launch also yields null, without this process publishing over its endpoint;
     * [onRefused] tells the caller which of the two happened so it can run locally. */
    fun acquireOrDelegate(
        portFile: File,
        logger: Logger,
        request: LaunchRequest,
        replyTimeoutMillis: Long = DEFAULT_TIMEOUT_MILLIS,
        onBeginShutdown: () -> Unit = {},
        onQuery: (String) -> Boolean? = { false },
        onRefused: () -> Unit = {},
        onLaunchReceived: (LaunchRequest, Long, String?) -> Boolean,
    ): SingleInstanceListener? {
        while (true) {
            when (delegateToExisting(portFile, request, logger, replyTimeoutMillis) {}) {
                Delegation.Delegated -> {
                    return null
                }

                // The primary is alive and keeps its endpoint: this launch runs on its own.
                Delegation.Refused -> {
                    onRefused()
                    return null
                }

                Delegation.Absent -> {
                    Unit
                }
            }
            val primary =
                withPortFileLock(portFile) {
                    // The endpoint file is the claim: bind and publish before releasing the lock.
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
        onProbeFailedBeforeCleanup: () -> Unit = {
        },
    ): Boolean = delegateToExisting(portFile, request, logger, replyTimeoutMillis, onProbeFailedBeforeCleanup) == Delegation.Delegated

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
    private val onBeginShutdown: () -> Unit = {
    },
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

    internal fun start() =
        apply {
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
            // Keep the listener serving committed decisions while replies drain: a sender whose "OK"
            // missed its deadline must still learn the outcome instead of starting a duplicate.
            runCatching { server.close() }
            hook?.let { runCatching { Runtime.getRuntime().removeShutdownHook(it) } }
            listener?.takeIf { it !== current }?.join()
            // A confirmation accepted while the replies drain has a committed answer to flush, so
            // join it before any socket is closed rather than cutting off its "OK".
            while (true) {
                val remaining = synchronized(stateLock) { clients.values.toList() }.filter { it !== current }
                if (remaining.isEmpty()) break
                remaining.forEach { runCatching { it.join() } }
            }
            synchronized(stateLock) { clients.keys.toList() }.forEach { runCatching { it.close() } }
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
                    // Read-only, and still answered during teardown: a committed decision stays reachable.
                    if (first.startsWith("_query=")) {
                        synchronized(stateLock) { reading.remove(socket) }
                        val parts = first.removePrefix("_query=").split('&')
                        val cutoff = parts.getOrNull(1)?.removePrefix("deadline=")?.toLongOrNull()
                        // Observe expiry before reading the decision: past its cutoff the admission
                        // registers nothing (accept() checks the same cutoff under the same lock), so a
                        // null read is definitive, not a snapshot taken before a registration.
                        val expired = cutoff == null || System.currentTimeMillis() > cutoff
                        val status = onQuery(parts.first().trim())
                        val answer =
                            when {
                                status != null -> if (status) "OK" else "NO"
                                expired -> "NO"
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
                    if (!synchronized(stateLock) { !closed && reading.remove(socket) }) {
                        reply(socket, "NO")
                        return@use
                    }
                    val request = LaunchRequest.fromPayload(line) ?: return@use
                    // One absolute cutoff for admission too: a slow payload or a stalled worker must not
                    // register a window after that sender has fallen back.
                    val admitCutoff = minOf(deadline - 400L, System.currentTimeMillis() + SingleInstanceHelper.DEFAULT_TIMEOUT_MILLIS)
                    val admitted = admitCutoff > System.currentTimeMillis() && onLaunchReceived(request, admitCutoff, launchId)
                    reply(socket, if (admitted) "OK" else "NO")
                }.onFailure { if (!closed) logger.w(it) { "Failed to handle a single-instance launch" } }
            }
        } finally {
            reading.remove(socket)
            synchronized(stateLock) { clients.remove(socket) }
        }
    }

    private fun reply(
        socket: Socket,
        text: String,
    ) {
        socket.getOutputStream().write("$text\n".toByteArray(Charsets.UTF_8))
        socket.getOutputStream().flush()
    }
}
