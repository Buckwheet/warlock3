package warlockfe.warlock3.app

import co.touchlab.kermit.Logger
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import warlockfe.warlock3.core.sge.SgeSettings
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.net.ConnectException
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
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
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
    val tabbed: Boolean = false,
) {
    val hasLoginTarget: Boolean get() = autoConnectName != null || salFile != null || (host != null && port != null && key != null)

    fun sgeSettings(defaults: SgeSettings) =
        SgeSettings(sgeHost ?: defaults.host, sgePort ?: defaults.port, defaults.certificate, sgeSecure ?: defaults.secure)

    fun toPayload(): String =
        listOf(autoConnectName, width, height, positionX, positionY, host, port, key)
            .plus(listOf(salFile, sgeHost, sgePort, sgeSecure, exitOnDisconnect, tabbed))
            .joinToString("|") { value -> value?.let { "=" + URLEncoder.encode(it.toString(), Charsets.UTF_8) } ?: "" }

    companion object {
        private const val FIELD_COUNT = 14

        fun fromPayload(line: String): LaunchRequest? {
            val fields =
                line
                    .removePrefix("\uFEFF")
                    .trim()
                    .takeIf { it.isNotEmpty() }
                    ?.split('|') ?: return null
            if (fields.size != FIELD_COUNT) return null

            fun text(index: Int) = decode(fields[index])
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
                tabbed = text(13)?.toBooleanStrictOrNull() ?: false,
            )
        }

        private fun decode(value: String): String? {
            val encoded = value.takeIf { it.isNotEmpty() }?.removePrefix("=") ?: return null
            return runCatching { URLDecoder.decode(encoded, Charsets.UTF_8) }.getOrDefault(encoded)
        }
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
        return runBlocking { withTimeoutOrNull(remaining) { launch.decision.await() } } ?: synchronized(lock) {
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

    fun refuseAll() =
        synchronized(lock) {
            accepting = false
            pending.forEach { if (it.outcome == null) refuse(it) }
        }

    private fun refuse(launch: PendingLaunch): Boolean {
        launch.outcome = false
        launch.id?.let { settled[it] = false }
        launch.decision.complete(false)
        return false
    }
}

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
        val next = input.read()
        if (next == -1) return null
        if (next == '\n'.code) return line.toString()
        if (next != '\r'.code) line.append(next.toChar())
    }
}

private fun Socket.reply(text: String) {
    getOutputStream().write("$text\n".toByteArray(Charsets.UTF_8))
    getOutputStream().flush()
}

private val writeTimer: ScheduledExecutorService =
    Executors.newSingleThreadScheduledExecutor { Thread(it, "Warlock-SingleInstance-WriteTimer").apply { isDaemon = true } }

// Bound the write by [deadline]; a watchdog close is our deadline, not evidence of peer loss.
private fun Socket.replyBefore(
    deadline: Long,
    text: String,
    timedOut: AtomicBoolean,
) {
    val remaining = deadline - System.currentTimeMillis()
    if (remaining <= 0) throw SocketTimeoutException("deadline passed")
    val abort =
        writeTimer.schedule(
            {
                timedOut.set(true)
                runCatching { close() }
            },
            remaining,
            TimeUnit.MILLISECONDS,
        )
    try {
        reply(text)
    } finally {
        abort.cancel(false)
    }
}

object SingleInstanceHelper {
    private const val HOST = "127.0.0.1"
    internal const val DEFAULT_TIMEOUT_MILLIS = 5000L
    private const val QUERY_TIMEOUT_MILLIS = 500
    internal const val QUERY_TOTAL_TIMEOUT_MILLIS = 2000L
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

    private fun readEndpoint(portFile: File): Pair<Int, String>? =
        runCatching {
            val (port, token) = portFile.readText().trim().split(':', limit = 2)
            port.toIntOrNull()?.takeIf { it in 1..65535 && token.isNotEmpty() }?.let { it to token }
        }.getOrNull()

    private enum class Reply { Ok, Refused, Pending, Ambiguous, Stale, Unreachable }

    private enum class Delegation { Delegated, Refused, Absent, Unknown }

    private fun exchange(
        port: Int,
        token: String,
        request: String,
        deadline: Long,
        confirming: Boolean = false,
    ): Reply =
        Socket().use { socket ->
            var verified = false
            var submitted = false
            val timedOut = AtomicBoolean(false)

            // A local deadline proves nothing about the peer: refuse an undelivered launch, keep polling for a delivered one.
            fun expired() = if (confirming || submitted) Reply.Ambiguous else Reply.Refused
            try {
                val budget = deadline - System.currentTimeMillis()
                if (budget <= 0) return@use expired()
                socket.connect(InetSocketAddress(HOST, port), budget.coerceAtMost(Int.MAX_VALUE.toLong()).toInt())
                val input = socket.getInputStream()
                socket.replyBefore(deadline, "_hello=$token", timedOut)
                val hello = readLine(socket, input, deadline)
                if (hello != "WARLOCK:$token") {
                    if (hello == null && System.currentTimeMillis() >= deadline) return@use expired()
                    return@use if (confirming) Reply.Ambiguous else Reply.Stale
                }
                verified = true
                socket.replyBefore(deadline, request, timedOut)
                submitted = true
                when (readLine(socket, input, deadline)) {
                    "OK" -> Reply.Ok
                    "NO" -> Reply.Refused
                    "PENDING" -> Reply.Pending
                    else -> Reply.Ambiguous
                }
            } catch (e: IOException) {
                when {
                    // The watchdog's mid-write close is our own deadline, not the peer's loss.
                    timedOut.get() -> expired()

                    e is ConnectException -> Reply.Unreachable

                    confirming || submitted -> Reply.Ambiguous

                    verified -> Reply.Refused

                    e is SocketTimeoutException -> expired()

                    else -> Reply.Stale
                }
            }
        }

    private fun delegateToExisting(
        portFile: File,
        request: LaunchRequest,
        logger: Logger,
        replyTimeoutMillis: Long,
        confirmTimeoutMillis: Long,
        onProbeFailedBeforeCleanup: () -> Unit,
    ): Delegation {
        val (port, token) =
            portFile.withPortFileLock { readEndpoint(portFile).also { if (it == null) portFile.delete() } }
                ?: return Delegation.Absent
        val id = UUID.randomUUID().toString()
        val deadline = System.currentTimeMillis() + replyTimeoutMillis
        // Confirmations are retried within their own bound; a silent peer must not keep the caller polling forever.
        val confirmDeadline = deadline + confirmTimeoutMillis
        var reply = exchange(port, token, "_deadline=$deadline&id=$id\n${request.toPayload()}", deadline)
        // Once submitted, only a refusal proves no window was registered; a lost endpoint is unknown.
        val submitted = reply == Reply.Ambiguous || reply == Reply.Pending
        while (true) {
            if (reply == Reply.Ok) return Delegation.Delegated
            if (reply == Reply.Refused) return Delegation.Refused
            if (reply == Reply.Stale || reply == Reply.Unreachable) {
                return if (submitted) Delegation.Unknown else break
            }
            val remaining = confirmDeadline - System.currentTimeMillis()
            // The launch is committed once submitted: expiry is unknown, not a reason to fall back.
            if (remaining <= 0) return Delegation.Unknown
            Thread.sleep(minOf(50L, remaining))
            val attemptDeadline = minOf(System.currentTimeMillis() + QUERY_TIMEOUT_MILLIS, confirmDeadline)
            reply = exchange(port, token, "_query=$id&deadline=$deadline", attemptDeadline, confirming = true)
        }
        onProbeFailedBeforeCleanup()
        removePortFile(portFile, port, token, logger)
        return Delegation.Absent
    }

    fun acquireOrDelegate(
        portFile: File,
        logger: Logger,
        request: LaunchRequest,
        replyTimeoutMillis: Long = DEFAULT_TIMEOUT_MILLIS,
        confirmTimeoutMillis: Long = QUERY_TOTAL_TIMEOUT_MILLIS,
        onBeginShutdown: () -> Unit = {},
        onQuery: (String) -> Boolean? = { false },
        onRefused: () -> Unit = {},
        onLaunchReceived: (LaunchRequest, Long, String?) -> Boolean,
    ): SingleInstanceListener? {
        while (true) {
            when (delegateToExisting(portFile, request, logger, replyTimeoutMillis, confirmTimeoutMillis) {}) {
                Delegation.Delegated, Delegation.Unknown -> return null
                Delegation.Refused -> return null.also { onRefused() }
                Delegation.Absent -> Unit
            }
            val primary =
                portFile.withPortFileLock {
                    if (readEndpoint(portFile) != null) return@withPortFileLock null
                    val server =
                        runCatching { ServerSocket(0, 50, InetAddress.getByName(HOST)) }.getOrNull()
                            ?: throw IOException("Could not start the single-instance listener")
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
        confirmTimeoutMillis: Long = QUERY_TOTAL_TIMEOUT_MILLIS,
        onProbeFailedBeforeCleanup: () -> Unit = {},
    ): Boolean =
        delegateToExisting(portFile, request, logger, replyTimeoutMillis, confirmTimeoutMillis, onProbeFailedBeforeCleanup)
            // An unknown outcome may already be a registered window; never replay it locally.
            .let { it != Delegation.Refused && it != Delegation.Absent }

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
                abort = clients.filterKeys { reading.remove(it) }.toList()
                hook = shutdownHook.also { shutdownHook = null }
                listener = this.listener
                true
            }
        if (!closer) {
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
            // Sockets still in `reading` never committed to a reply; cut them off before joining.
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
                    val cutoff = System.currentTimeMillis() + SingleInstanceHelper.DEFAULT_TIMEOUT_MILLIS
                    val input = socket.getInputStream()
                    val read = { deadline: Long -> runCatching { readLine(socket, input, deadline) }.getOrNull() }
                    if (read(cutoff) != "_hello=$token") return@use socket.reply("STALE")
                    socket.reply("WARLOCK:$token")
                    val first = read(cutoff) ?: return@use
                    if (first.startsWith("_query=")) {
                        synchronized(stateLock) { reading.remove(socket) }
                        val parts = first.removePrefix("_query=").split('&')
                        val queryCutoff = parts.getOrNull(1)?.removePrefix("deadline=")?.toLongOrNull()
                        // Observe expiry before the decision: accept() checks the same cutoff under the lock.
                        val expired = queryCutoff == null || System.currentTimeMillis() > queryCutoff
                        val status = onQuery(parts.first().trim())
                        socket.reply(status?.let { if (it) "OK" else "NO" } ?: if (expired) "NO" else "PENDING")
                        return@use
                    }
                    val header = first.removePrefix("_deadline=").split('&')
                    val deadline = header.firstOrNull()?.toLongOrNull() ?: return@use
                    val launchId = header.drop(1).firstOrNull { it.startsWith("id=") }?.removePrefix("id=")
                    // A complete frame before the caller's deadline, not a late line or a claimed one.
                    val line = read(minOf(deadline, cutoff)) ?: return@use socket.reply("NO")
                    afterPayloadRead?.invoke()
                    if (!synchronized(stateLock) { !closed && reading.remove(socket) }) return@use socket.reply("NO")
                    val request = LaunchRequest.fromPayload(line) ?: return@use socket.reply("NO")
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
