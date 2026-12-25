package warlockfe.warlock3.compose.util

import io.ktor.client.HttpClient
import io.ktor.client.engine.cio.CIO
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import kotlinx.coroutines.Job
import kotlinx.coroutines.job
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonPrimitive
import warlockfe.warlock3.compose.crash.CrashReporter
import java.io.ByteArrayOutputStream
import java.util.UUID
import java.util.zip.GZIPOutputStream
import kotlin.concurrent.thread

internal const val POSTHOG_CRASH_ENDPOINT = "https://us.i.posthog.com/batch/"
internal const val POSTHOG_CRASH_API_KEY = "phc_snMgoDEM3dEDGLNwVw3yACAxjq5kNBcTr5SUSJXGWGS9"
internal const val CRASH_UPLOAD_TIMEOUT_MS = 5_000L

private val QUOTED_PATHS = Regex(""""[^"<>\r\n]*[/\\][^"<>\r\n]*"|'[^'<>\r\n]*[/\\][^'<>\r\n]*'""")
private val UNQUOTED_PATHS =
    Regex(
        """file:(?://)?[^\s"'<>]+|[A-Za-z]:[\\/][^\s"'<>]*|\\\\[^\s"'<>]+|(?<![^\s"'<>/\\:])/[^\s"'<>]+|[^\s"'<>/\\]+(?:[\\/][^\s"'<>/\\]+)+""",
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

    @Synchronized
    override fun start(onReport: (eventId: String, json: String) -> Unit) {
        if (!isRelease || installed != null) return
        val chain = Thread.getDefaultUncaughtExceptionHandler()
        lateinit var handler: Thread.UncaughtExceptionHandler
        handler =
            Thread.UncaughtExceptionHandler { t, e ->
                if (installed === handler) runCatching { report(e, onReport) }.getOrNull()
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

    internal fun report(
        error: Throwable,
        onReport: (String, String) -> Unit,
    ) {
        val json = buildPayload(error)
        runCatching { onReport(UUID.randomUUID().toString(), json) }.getOrNull()
        runCatching { upload(json) }.getOrNull()
    }

    private fun upload(json: String) {
        val body = ByteArrayOutputStream().also { o -> GZIPOutputStream(o).use { it.write(json.toByteArray()) } }.toByteArray()
        val deadlineNs = System.nanoTime() + CRASH_UPLOAD_TIMEOUT_MS * 1_000_000L
        val upload = deadlineNs to Job()
        val worker =
            thread(isDaemon = true) {
                uploadOnThread.set(upload)
                runCatching { transport(POSTHOG_CRASH_ENDPOINT, body) }.getOrNull()
            }
        val interrupted = runCatching { worker.join(CRASH_UPLOAD_TIMEOUT_MS - 500L) }.isFailure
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
                "\"\$exception_type\":${str(throwable::class.java.name)},\"\$exception_message\":${str(scrubMessage(throwable.message))}," +
                "\"\$exception_stack_trace\":${str(stackTrace(throwable))}"
        val event = """{"event":"${'$'}exception","distinct_id":${str(UUID.randomUUID())},"properties":{$props}}"""
        return """{"api_key":${str(POSTHOG_CRASH_API_KEY)},"batch":[$event]}"""
    }

    private fun scrubMessage(message: String?): String {
        val s = message.orEmpty().replace(QUOTED_PATHS, "<path>")
        return when {
            !UNQUOTED_PATHS.containsMatchIn(s) -> s
            s.any(Char::isWhitespace) -> "<redacted>"
            else -> s.replace(UNQUOTED_PATHS, "<path>")
        }.take(500)
    }

    private fun stackTrace(throwable: Throwable): String =
        throwable.stackTrace.take(30).joinToString("\n") { f ->
            "${f.className}.${f.methodName}(${f.fileName ?: "Unknown Source"}:${if (f.lineNumber >= 0) f.lineNumber else "?"})"
        }
}

internal fun postToPostHog(
    url: String,
    body: ByteArray,
): Boolean =
    runCatching {
        val (deadlineNs, job) = uploadOnThread.get() ?: ((System.nanoTime() + CRASH_UPLOAD_TIMEOUT_MS * 1_000_000L) to Job())
        val ms = (deadlineNs - System.nanoTime()) / 1_000_000L
        if (job.isCancelled || ms <= 0L) return false
        runBlocking {
            val outer = coroutineContext.job
            job.invokeOnCompletion { outer.cancel() }
            HttpClient(CIO).use { c ->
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
