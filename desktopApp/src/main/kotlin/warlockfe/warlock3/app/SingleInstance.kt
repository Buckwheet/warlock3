package warlockfe.warlock3.app

import co.touchlab.kermit.Logger
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File
import java.io.IOException
import java.io.InputStream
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

class LaunchAdmission(
    private val lock: Any = Any(),
    val timeoutMillis: Long = SingleInstanceHelper.DEFAULT_TIMEOUT_MILLIS,
) {
    private var accepting = true
    private val pending = mutableSetOf<PendingLaunch>()
    private val settled = mutableMapOf<String, Boolean>()
    val requests = Channel<PendingLaunch>(Channel.UNLIMITED)

    /** Settle no later than the absolute epoch [cutoffMillis]: waiting for the lock counts against it. */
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
                pending.remove(launch)
                launch.outcome ?: refuse(launch)
            }
    }

    fun statusOf(id: String): Boolean? = synchronized(lock) { settled[id] }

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

private typealias Endpoint = Pair<Int, String>

private fun readLine(
    socket: Socket,
    input: InputStream,
    deadline: Long,
): String? {
    val line = StringBuilder()
    while (true) {
        val remaining = deadline - System.currentTimeMillis()
        if (remaining <= 0) return null
        socket.soTimeout = remaining.coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
        val next = runCatching { input.read() }.getOrNull() ?: return null
        if (next == -1) return null
        if (next == '\n'.code) return line.toString()
        if (next != '\r'.code) line.append(next.toChar())
    }
}

private fun Socket.reply(text: String) {
    getOutputStream().write("$text\n".toByteArray(Charsets.UTF_8))
    getOutputStream().flush()
}

object SingleInstanceHelper {
    private const val HOST = "127.0.0.1"
    internal const val DEFAULT_TIMEOUT_MILLIS = 5000L
    private const val QUERY_TIMEOUT_MILLIS = 500
    private val processLocks = ConcurrentHashMap<String, ReentrantLock>()

    private fun <T> File.withPortFileLock(block: () -> T): T {
        val lockFile = File("$path.lock")
        val key = runCatching { lockFile.canonicalPath }.getOrDefault(lockFile.absolutePath)
        return processLocks.computeIfAbsent(key) { ReentrantLock() }.withLock {
            parentFile?.mkdirs()
            FileChannel
                .open(lockFile.toPath(), StandardOpenOption.CREATE, StandardOpenOption.WRITE)
                .use { channel -> channel.lock().use { block() } }
        }
    }

    private fun readEndpoint(portFile: File): Endpoint? =
        runCatching {
            val fields = portFile.readText().trim().split(':', limit = 2)
            val port = fields[0].toIntOrNull()?.takeIf { it in 1..65535 } ?: return@runCatching null
            val token = fields.getOrNull(1)?.takeIf { it.isNotEmpty() } ?: return@runCatching null
            port to token
        }.getOrNull()

    private enum class Reply { Ok, Refused, Pending, Ambiguous, Stale, Unreachable }

    private enum class Delegation { Delegated, Refused, Absent }

    private fun exchange(
        port: Int,
        token: String,
        request: String,
        deadline: Long,
    ): Reply =
        Socket().use { socket ->
            var verified = false
            try {
                val connectBudget = deadline - System.currentTimeMillis()
                if (connectBudget <= 0) return@use Reply.Ambiguous
                socket.connect(InetSocketAddress(HOST, port), connectBudget.coerceAtMost(Int.MAX_VALUE.toLong()).toInt())
                val input = socket.getInputStream()
                socket.getOutputStream().write("_hello=$token\n".toByteArray(Charsets.UTF_8))
                socket.getOutputStream().flush()
                // A reused port returning EOF must not leave every later launch polling forever.
                if (readLine(socket, input, deadline) != "WARLOCK:$token") return@use Reply.Stale
                verified = true
                socket.getOutputStream().write("$request\n".toByteArray(Charsets.UTF_8))
                socket.getOutputStream().flush()
                val frame = readLine(socket, input, deadline) ?: return@use Reply.Ambiguous
                // An unknown frame proves "not the primary" on a launch; a confirmation may still settle.
                when (frame) {
                    "OK" -> Reply.Ok
                    "NO" -> Reply.Refused
                    "PENDING" -> Reply.Pending
                    else -> if (request.startsWith("_query=")) Reply.Ambiguous else Reply.Stale
                }
            } catch (e: IOException) {
                when {
                    e is ConnectException -> Reply.Unreachable
                    verified -> Reply.Ambiguous
                    else -> Reply.Stale
                }
            }
        }

    private fun delegateToPort(
        port: Int,
        token: String,
        request: LaunchRequest,
        deadline: Long,
    ): Delegation {
        val id = UUID.randomUUID().toString()
        when (exchange(port, token, "_deadline=$deadline&id=$id\n${request.toPayload()}", deadline)) {
            Reply.Ok -> return Delegation.Delegated
            Reply.Refused -> return Delegation.Refused
            Reply.Stale, Reply.Unreachable -> return Delegation.Absent
            Reply.Pending, Reply.Ambiguous -> Unit
        }
        // Only an explicit decision or a refused connection ends confirmation; anything else may be live.
        while (true) {
            val query = exchange(port, token, "_query=$id&deadline=$deadline", System.currentTimeMillis() + QUERY_TIMEOUT_MILLIS)
            when (query) {
                Reply.Ok -> return Delegation.Delegated
                Reply.Refused -> return Delegation.Refused
                Reply.Stale, Reply.Unreachable -> return Delegation.Absent
                Reply.Pending, Reply.Ambiguous -> Thread.sleep(50)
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
        val endpoint =
            portFile.withPortFileLock { readEndpoint(portFile).also { if (it == null) portFile.delete() } }
                ?: return Delegation.Absent
        val outcome = delegateToPort(endpoint.first, endpoint.second, request, System.currentTimeMillis() + replyTimeoutMillis)
        if (outcome != Delegation.Absent) return outcome
        // Only an endpoint that proved stale is retired here; a refusal belongs to a live primary.
        onProbeFailedBeforeCleanup()
        removePortFile(portFile, endpoint.first, endpoint.second, logger)
        return Delegation.Absent
    }

    /** Become the primary, or delegate to the owner of [portFile] and return null. */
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
                Delegation.Delegated -> return null
                Delegation.Refused -> return null.also { onRefused() }
                Delegation.Absent -> Unit
            }
            val primary =
                portFile.withPortFileLock {
                    if (readEndpoint(portFile) != null) return@withPortFileLock null
                    val server =
                        runCatching { ServerSocket(0, 50, InetAddress.getByName(HOST)) }
                            .onFailure { logger.e(it) { "Could not start the single-instance listener" } }
                            .getOrNull() ?: throw IOException("Could not start the single-instance listener")
                    val token = UUID.randomUUID().toString().replace("-", "")
                    runCatching { portFile.writeText("${server.localPort}:$token") }
                        .onFailure {
                            logger.e(it) { "Could not write ${portFile.absolutePath}" }
                            server.close()
                        }.getOrThrow()
                    SingleInstanceListener(server, token, portFile, logger, onLaunchReceived, onQuery, onBeginShutdown).start()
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
    ): Boolean = delegateToExisting(portFile, request, logger, replyTimeoutMillis, onProbeFailedBeforeCleanup) == Delegation.Delegated

    fun removePortFile(
        portFile: File,
        port: Int,
        token: String,
        logger: Logger,
    ) {
        runCatching {
            portFile.withPortFileLock {
                val current = readEndpoint(portFile)
                if (current == null || current == (port to token)) portFile.delete()
            }
        }.onFailure { logger.w(it) { "Could not clean up ${portFile.absolutePath}" } }
    }
}

class SingleInstanceListener internal constructor(
    private val server: ServerSocket,
    internal val token: String,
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
        val workers: List<Thread>
        var abort: List<Pair<Socket, Thread>> = emptyList()
        var hook: Thread? = null
        var listener: Thread? = null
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
            // Hang up late readers before joining them: a stalled header must not hold application exit.
            runCatching { server.close() }
            hook?.let { runCatching { Runtime.getRuntime().removeShutdownHook(it) } }
            listener?.takeIf { it !== current }?.join()
            synchronized(stateLock) { clients.filterKeys { reading.remove(it) }.keys.toList() }
                .forEach { runCatching { it.close() } }
            synchronized(stateLock) { clients.values.toList() }
                .forEach { if (it !== current) runCatching { it.join() } }
            SingleInstanceHelper.removePortFile(portFile, localPort, token, logger)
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
                    // The header shares one absolute epoch, so a trickled byte cannot keep it alive.
                    val cutoff = System.currentTimeMillis() + SingleInstanceHelper.DEFAULT_TIMEOUT_MILLIS
                    val input = socket.getInputStream()
                    if (readLine(socket, input, cutoff) != "_hello=$token") return@use socket.reply("STALE")
                    socket.reply("WARLOCK:$token")
                    val first = readLine(socket, input, cutoff) ?: return@use
                    if (first.startsWith("_query=")) {
                        synchronized(stateLock) { reading.remove(socket) }
                        val parts = first.removePrefix("_query=").split('&')
                        val queryCutoff = parts.getOrNull(1)?.removePrefix("deadline=")?.toLongOrNull()
                        // Observe expiry before the decision: accept() checks the same cutoff under the lock.
                        val expired = queryCutoff == null || System.currentTimeMillis() > queryCutoff
                        val status = onQuery(parts.first().trim())
                        val answer =
                            when {
                                status != null -> if (status) "OK" else "NO"
                                expired -> "NO"
                                else -> "PENDING"
                            }
                        socket.reply(answer)
                        return@use
                    }
                    val header = first.removePrefix("_deadline=").split('&')
                    val deadline = header.firstOrNull()?.toLongOrNull() ?: return@use
                    val launchId = header.drop(1).firstOrNull { it.startsWith("id=") }?.removePrefix("id=")
                    socket.soTimeout =
                        (deadline - System.currentTimeMillis()).coerceIn(1L, SingleInstanceHelper.DEFAULT_TIMEOUT_MILLIS).toInt()
                    val line = input.bufferedReader(Charsets.UTF_8).readLine() ?: return@use
                    afterPayloadRead?.invoke()
                    if (!synchronized(stateLock) { !closed && reading.remove(socket) }) return@use socket.reply("NO")
                    val request = LaunchRequest.fromPayload(line) ?: return@use
                    // One absolute cutoff for admission too: a stalled worker cannot register after fallback.
                    val admitCutoff = minOf(deadline - 400L, System.currentTimeMillis() + SingleInstanceHelper.DEFAULT_TIMEOUT_MILLIS)
                    val admitted = admitCutoff > System.currentTimeMillis() && onLaunchReceived(request, admitCutoff, launchId)
                    socket.reply(if (admitted) "OK" else "NO")
                }.onFailure { if (!closed) logger.w(it) { "Failed to handle a single-instance launch" } }
            }
        } finally {
            reading.remove(socket)
            synchronized(stateLock) { clients.remove(socket) }
        }
    }
}
