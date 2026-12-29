@file:Suppress("ktlint:standard:function-signature", "ktlint:standard:class-signature")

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
import warlockfe.warlock3.compose.crash.SynchronousCrashReporter
import warlockfe.warlock3.compose.crash.TELEMETRY_APP_NAME
import warlockfe.warlock3.compose.crash.TELEMETRY_SCHEMA
import warlockfe.warlock3.compose.crash.telemetryChannel
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileNotFoundException
import java.io.RandomAccessFile
import java.net.InetAddress
import java.time.LocalDate
import java.util.UUID
import java.util.zip.GZIPOutputStream
import kotlin.concurrent.thread

internal const val POSTHOG_CRASH_ENDPOINT = "https://us.i.posthog.com/batch/"
internal const val POSTHOG_CRASH_API_KEY = "phc_snMgoDEM3dEDGLNwVw3yACAxjq5kNBcTr5SUSJXGWGS9"
internal const val CRASH_UPLOAD_TIMEOUT_MS = 5_000L

// #272: every kind of crash reaches us once. The same fingerprint is sent once in a launch and
// at most this many times in a day from one computer; all kinds together at most this many.
internal const val CRASH_DAY_LIMIT_PER_KIND = 3
internal const val CRASH_DAY_LIMIT_TOTAL = 20

// The count file is read with a bounded read and a non-blocking lock so it can never delay or
// stop the end of the app (#272: at most 100 ms for it).
private const val CRASH_COUNT_MAX_BYTES = 64 * 1024

/**
 * #272: how many crashes of each kind this computer sent today, as a small file in the crash
 * reports folder — a date, a total and one line per fingerprint — with nothing that identifies
 * anyone. A file that cannot be read, is locked or is too big fails open: the crash is sent.
 */
private class CrashDailyCounts(
    private val file: File,
    private val today: () -> String = { LocalDate.now().toString() },
) {
    class Decision(
        val send: Boolean,
        val repeated: Long,
    )

    fun admit(
        fingerprint: String,
        maySend: Boolean,
    ): Decision = runCatching { admitLocked(fingerprint, maySend) }.getOrNull() ?: Decision(true, 0)

    private fun admitLocked(
        fingerprint: String,
        maySend: Boolean,
    ): Decision? {
        file.parentFile?.mkdirs()
        RandomAccessFile(file, "rw").use { raf ->
            // Non-blocking: a crash never waits for another process's count (#272).
            val lock = raf.channel.tryLock() ?: return null
            lock.use {
                val length = minOf(raf.length(), CRASH_COUNT_MAX_BYTES.toLong()).toInt()
                val lines =
                    ByteArray(length)
                        .also { raf.readFully(it) }
                        .decodeToString()
                        .lineSequence()
                        .filter { it.isNotBlank() }
                        .toList()
                val todayName = today()
                val counts = mutableMapOf<String, Pair<Int, Int>>()
                var total = 0
                if (lines.firstOrNull() == todayName) {
                    total = lines.getOrNull(1)?.removePrefix("total ")?.toIntOrNull() ?: 0
                    lines.drop(2).forEach { line ->
                        val parts = line.split('\t')
                        val sends = parts.getOrNull(1)?.toIntOrNull()
                        val repeats = parts.getOrNull(2)?.toIntOrNull()
                        if (parts.size == 3 && sends != null && repeats != null) counts[parts[0]] = sends to repeats
                    }
                }
                val (sends, repeats) = counts[fingerprint] ?: (0 to 0)
                val send = maySend && total < CRASH_DAY_LIMIT_TOTAL && sends < CRASH_DAY_LIMIT_PER_KIND
                counts[fingerprint] = (sends + if (send) 1 else 0) to if (send) 0 else repeats + 1
                val out = StringBuilder()
                out
                    .append(todayName)
                    .append('\n')
                    .append("total ")
                    .append(total + if (send) 1 else 0)
                    .append('\n')
                counts.forEach { (fp, v) ->
                    out
                        .append(fp)
                        .append('\t')
                        .append(v.first)
                        .append('\t')
                        .append(v.second)
                        .append('\n')
                }
                raf.setLength(0)
                raf.write(out.toString().toByteArray(Charsets.UTF_8))
                return Decision(send, repeats.toLong())
            }
        }
    }
}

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
    private val installHandler: Boolean = true,
    private val crashCountFile: File? = null,
    private val transport: (url: String, gzippedBody: ByteArray) -> Boolean = { url, body -> postToPostHog(url, body) },
) : CrashReporter, SynchronousCrashReporter {
    private var previous: Thread.UncaughtExceptionHandler? = null

    // #272: the same crash is sent once in a launch. Crash reports have their own limit; the
    // telemetry limits never stop one and a crash never uses theirs.
    private val sentFingerprints = mutableSetOf<String>()
    private val dailyCounts: CrashDailyCounts? = crashCountFile?.let(::CrashDailyCounts)

    @Volatile private var installed: Thread.UncaughtExceptionHandler? = null

    @Volatile private var reportCallback: ((eventId: String, json: String) -> Unit)? = null

    @Synchronized
    override fun start(onReport: (eventId: String, json: String) -> Unit) {
        if (!isRelease || installed != null) return
        reportCallback = onReport
        if (!installHandler) return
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
    }

    override fun report(error: Throwable, timeoutMs: Long) {
        reportCallback?.let { report(error, timeoutMs, it) }
    }

    internal fun report(error: Throwable, timeoutMs: Long = CRASH_UPLOAD_TIMEOUT_MS, onReport: (String, String) -> Unit) {
        if (timeoutMs <= 0L) return
        val fingerprint = fingerprint(error)
        val decision =
            dailyCounts
                ?.let { counts ->
                    val maySend = synchronized(this) { sentFingerprints.add(fingerprint) }
                    counts.admit(fingerprint, maySend)
                }
                ?: CrashDailyCounts.Decision(true, 0)
        val json = buildPayload(error, fingerprint, decision.repeated)
        if (!decision.send) {
            // Not sent, but still saved on the computer (#272).
            runCatching { onReport(UUID.randomUUID().toString(), json) }.getOrNull()
            return
        }
        runCatching { upload(json, timeoutMs) { onReport(UUID.randomUUID().toString(), json) } }.getOrNull()
    }

    private fun upload(json: String, timeoutMs: Long, beforeUpload: () -> Unit) {
        val body = ByteArrayOutputStream().also { o -> GZIPOutputStream(o).use { it.write(json.toByteArray()) } }.toByteArray()
        val deadlineNs = System.nanoTime() + timeoutMs * 1_000_000L
        val upload = deadlineNs to Job()
        val worker =
            thread(isDaemon = true) {
                runCatching { beforeUpload() }.getOrNull()
                if (!upload.second.isCancelled && System.nanoTime() < deadlineNs) {
                    uploadOnThread.set(upload)
                    runCatching { transport(POSTHOG_CRASH_ENDPOINT, body) }.getOrNull()
                }
            }
        val interrupted = runCatching { worker.join(timeoutMs - minOf(500L, timeoutMs / 2)) }.isFailure
        if (worker.isAlive) {
            upload.second.cancel()
            worker.interrupt()
            ((deadlineNs - System.nanoTime()) / 1_000_000L).let { if (it > 0 && !interrupted) runCatching { worker.join(it) }.getOrNull() }
        }
        if (interrupted) Thread.currentThread().interrupt()
    }

    private fun buildPayload(
        throwable: Throwable,
        fingerprint: String,
        repeated: Long,
    ): String {
        fun str(v: Any) = JsonPrimitive(v.toString()).toString()
        val props =
            "\"\$process_person_profile\":false,\"\$geoip_disable\":true," +
                "\"app\":${str(TELEMETRY_APP_NAME)},\"app_release\":${str("$platform@$version")}," +
                "\"channel\":${str(telemetryChannel(version))},\"schema\":${str(TELEMETRY_SCHEMA)}," +
                (if (repeated > 0L) "\"repeated\":$repeated," else "") +
                "\"\$exception_fingerprint\":${str(fingerprint)}," +
                "\"\$exception_type\":${str(throwable::class.java.name)},\"\$exception_message\":${str(scrubMessage(throwable))}," +
                "\"\$exception_stack_trace\":${str(stackTrace(throwable))}"
        val event = """{"event":"${'$'}exception","distinct_id":${str(UUID.randomUUID())},"properties":{$props}}"""
        return """{"api_key":${str(POSTHOG_CRASH_API_KEY)},"batch":[$event]}"""
    }

    /**
     * Groups equal crashes of both front ends apart: the app's name, the exception type and the
     * first three of our own stack frames. PostHog reads this as `$exception_fingerprint`.
     */
    private fun fingerprint(throwable: Throwable): String {
        val own =
            throwable.stackTrace
                .filter { it.className.startsWith("warlockfe.") }
                .take(3)
                .ifEmpty { throwable.stackTrace.take(3) }
        return (listOf(TELEMETRY_APP_NAME, throwable::class.java.name) + own.map { "${it.className}.${it.methodName}" }).joinToString("|")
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
