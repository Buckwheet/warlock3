package warlockfe.warlock3.compose.util

import io.ktor.client.HttpClient
import io.ktor.client.engine.cio.CIO
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import kotlinx.coroutines.Job
import kotlinx.coroutines.job
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonPrimitive
import warlockfe.warlock3.compose.crash.CrashReporter
import java.io.ByteArrayOutputStream
import java.io.FileNotFoundException
import java.net.InetAddress
import java.util.Collections
import java.util.UUID
import java.util.WeakHashMap
import java.util.zip.GZIPOutputStream
import kotlin.concurrent.thread

internal const val POSTHOG_CRASH_ENDPOINT = "https://us.i.posthog.com/batch/"
internal const val POSTHOG_CRASH_API_KEY = "phc_snMgoDEM3dEDGLNwVw3yACAxjq5kNBcTr5SUSJXGWGS9"
internal const val CRASH_UPLOAD_TIMEOUT_MS = 5_000L

private val QUOTED_PATHS =
    Regex(
        """(?:"[^"<>\r\n]*[/\\][^"<>\r\n]*"|'[^'<>\r\n]*[/\\][^'<>\r\n]*'|"[^"<>\r\n]*\.[A-Za-z][A-Za-z0-9]{0,7}"|'[^'<>\r\n]*\.[A-Za-z][A-Za-z0-9]{0,7}')""",
    )
private val UNQUOTED_PATHS =
    Regex(
        """file:(?://)?[^\s"'<>]+|[A-Za-z]:[\\/][^\s"'<>]*|\\\\[^\s"'<>]+|(?<![^\s"'<>/\\:])/[^\s"'<>]+|[^\s"'<>/\\]+(?:[\\/][^\s"'<>/\\]+)+""",
    )
private val FILESYSTEM_FAILURE =
    Regex(
        """\((?:No such file or directory|Is a directory|Not a directory|Permission denied|Operation not permitted|No space left on device|Read-only file system|File name too long|Too many open files|Input/output error|Access is denied|The system cannot find the (?:file|path) specified)\)|open failed:\s*E[A-Z0-9]+""",
    )
private val uploadOnThread = ThreadLocal<Pair<Long, Job>>()

/** Reports anonymous `$exception` events to PostHog on release builds when consented. */
class SentryCrashReporter(
    private val platform: String,
    private val version: String,
    private val isRelease: Boolean,
    private val transport: (url: String, gzippedBody: ByteArray) -> Boolean = { url, body -> postToPostHog(url, body) },
) : CrashReporter {
    private var previous: Thread.UncaughtExceptionHandler? = null

    @Volatile private var installed: Thread.UncaughtExceptionHandler? = null

    @Volatile private var reportCallback: ((eventId: String, json: String) -> Unit)? = null

    private val reported = Collections.synchronizedSet(Collections.newSetFromMap(WeakHashMap<Throwable, Boolean>()))

    @Synchronized
    override fun start(onReport: (eventId: String, json: String) -> Unit) {
        if (!isRelease || installed != null) return
        reportCallback = onReport
        val chain = Thread.getDefaultUncaughtExceptionHandler()
        lateinit var handler: Thread.UncaughtExceptionHandler
        handler =
            Thread.UncaughtExceptionHandler { t, e ->
                if (installed === handler) runCatching { report(e, onReport = onReport) }.getOrNull()
                chain?.uncaughtException(t, e) ?: e.printStackTrace()
            }
        previous = chain
        installed = handler
        Thread.setDefaultUncaughtExceptionHandler(handler)
    }

    @Synchronized
    override fun stop() {
        if (!isRelease) return
        val handler = installed ?: return
        installed = null
        if (Thread.getDefaultUncaughtExceptionHandler() === handler) Thread.setDefaultUncaughtExceptionHandler(previous)
        previous = null
        reportCallback = null
    }

    override fun report(error: Throwable) = report(error, CRASH_UPLOAD_TIMEOUT_MS)

    override fun report(
        error: Throwable,
        timeoutMs: Long,
    ) {
        if (!isRelease) return
        val callback = reportCallback ?: return
        report(error, timeoutMs, callback)
    }

    internal fun report(
        error: Throwable,
        timeoutMs: Long = CRASH_UPLOAD_TIMEOUT_MS,
        onReport: (String, String) -> Unit,
    ) {
        if (!reported.add(error)) return
        val json = buildPayload(error)
        runCatching { onReport(UUID.randomUUID().toString(), json) }.getOrNull()
        if (timeoutMs > 0L) runCatching { upload(json, timeoutMs) }.getOrNull()
    }

    private fun upload(
        json: String,
        timeoutMs: Long,
    ) {
        val body = ByteArrayOutputStream().also { o -> GZIPOutputStream(o).use { it.write(json.toByteArray()) } }.toByteArray()
        val budgetMs = timeoutMs.coerceAtLeast(1L)
        val deadlineNs = System.nanoTime() + budgetMs * 1_000_000L
        val upload = deadlineNs to Job()
        val worker =
            thread(isDaemon = true) {
                uploadOnThread.set(upload)
                runCatching { transport(POSTHOG_CRASH_ENDPOINT, body) }.getOrNull()
            }
        val interrupted = runCatching { worker.join(budgetMs - minOf(500L, budgetMs / 2)) }.isFailure
        if (worker.isAlive) {
            upload.second.cancel()
            worker.interrupt()
            ((deadlineNs - System.nanoTime()) / 1_000_000L).let { if (it > 0 && !interrupted) runCatching { worker.join(it) }.getOrNull() }
        }
        if (interrupted) Thread.currentThread().interrupt()
    }

    private fun buildPayload(throwable: Throwable): String {
        fun str(v: Any) = JsonPrimitive(v.toString()).toString()
        val props =
            "\"\$process_person_profile\":false,\"\$geoip_disable\":true,\"app_release\":${str("$platform@$version")}," +
                "\"\$exception_type\":${str(throwable::class.java.name)},\"\$exception_message\":${str(scrubMessage(throwable))}," +
                "\"\$exception_stack_trace\":${str(stackTrace(throwable))}"
        val event = """{"event":"${'$'}exception","distinct_id":${str(UUID.randomUUID())},"properties":{$props}}"""
        return """{"api_key":${str(POSTHOG_CRASH_API_KEY)},"batch":[$event]}"""
    }

    private fun scrubMessage(throwable: Throwable): String {
        val raw = throwable.message.orEmpty()
        if (pathBearing(throwable) || FILESYSTEM_FAILURE.containsMatchIn(raw)) return "<redacted>"
        val s = raw.replace(QUOTED_PATHS, "<path>")
        return when {
            !UNQUOTED_PATHS.containsMatchIn(s) -> s
            s.any(Char::isWhitespace) -> "<redacted>"
            else -> s.replace(UNQUOTED_PATHS, "<path>")
        }.take(500)
    }

    private fun pathBearing(throwable: Throwable): Boolean =
        throwable is FileNotFoundException ||
            generateSequence<Class<*>>(throwable::class.java) { it.superclass }.any { it.name == "java.nio.file.FileSystemException" }

    private fun stackTrace(throwable: Throwable): String =
        throwable.stackTrace.take(30).joinToString("\n") { f ->
            "${f.className}.${f.methodName}(${f.fileName ?: "Unknown Source"}:${if (f.lineNumber >= 0) f.lineNumber else "?"})"
        }
}

internal fun postToPostHog(
    url: String,
    body: ByteArray,
    lookup: (String) -> List<String> = { InetAddress.getAllByName(it).map { address -> address.hostAddress } },
): Boolean =
    runCatching {
        val (deadlineNs, job) = uploadOnThread.get() ?: ((System.nanoTime() + CRASH_UPLOAD_TIMEOUT_MS * 1_000_000L) to Job())
        val ms = (deadlineNs - System.nanoTime()) / 1_000_000L
        if (job.isCancelled || ms <= 0L) return false
        runBlocking {
            val outer = coroutineContext.job
            job.invokeOnCompletion { outer.cancel() }
            HttpClient(CIO) {
                engine {
                    dnsResolver = cancellableDnsResolver(lookup)
                }
            }.use { c ->
                withTimeout(ms) {
                    c.post(url) {
                        header("Content-Type", "application/json")
                        header("Content-Encoding", "gzip")
                        setBody(body)
                    }
                }.status.value in 200..299
            }
        }
    }.getOrDefault(false)

/**
 * Resolves on a daemon thread that cancellation can abandon and interrupt, so a blocked JVM lookup
 * cannot keep the engine alive past the upload deadline.
 */
private fun cancellableDnsResolver(lookup: (String) -> List<String>): suspend (String) -> List<String> =
    { host ->
        suspendCancellableCoroutine { continuation ->
            val worker =
                thread(isDaemon = true, name = "posthog-dns") {
                    val result = runCatching { lookup(host) }
                    if (continuation.isActive) continuation.resumeWith(result)
                }
            continuation.invokeOnCancellation { worker.interrupt() }
        }
    }
