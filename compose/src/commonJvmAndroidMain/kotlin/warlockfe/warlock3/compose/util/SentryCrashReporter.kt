package warlockfe.warlock3.compose.util

import kotlinx.serialization.json.JsonPrimitive
import warlockfe.warlock3.compose.crash.CrashReporter
import java.io.ByteArrayOutputStream
import java.net.HttpURLConnection
import java.net.URI
import java.util.UUID
import java.util.zip.GZIPOutputStream

internal const val POSTHOG_CRASH_ENDPOINT = "https://us.i.posthog.com/batch/"
internal const val POSTHOG_CRASH_API_KEY = "phc_snMgoDEM3dEDGLNwVw3yACAxjq5kNBcTr5SUSJXGWGS9"
internal const val CRASH_UPLOAD_TIMEOUT_MS = 5_000L

private val FILE_PATHS =
    Regex(
        "\"[^\"<>\\r\\n]*[/\\\\][^\"<>\\r\\n]*\"|'[^'<>\\r\\n]*[/\\\\][^'<>\\r\\n]*'|" +
            """file:(?://)?[^\s"'<>]+|[A-Za-z]:[\\/][^\s"'<>]*|\\\\[^\s"'<>]+|""" +
            """(?<![^\s"'<>/\\:])/[^\s"'<>]+|(?<![^\s"'<>/\\:])[^\s"'<>/\\]+(?:[\\/][^\s"'<>/\\]+)+""",
    )

private val uploadOnThread = ThreadLocal<Upload>()

/**
 * Whether it starts at all is the user's choice (see [warlockfe.warlock3.compose.crash.CrashReporting]).
 * [isRelease] is the build's: a dev/debug build reporting from someone's working tree is noise, so
 * when it is false [start] does nothing.
 */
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
            Thread.UncaughtExceptionHandler { thread, error ->
                if (installed === handler) runCatching { report(error, onReport) }
                chain?.uncaughtException(thread, error) ?: error.printStackTrace()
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
        runCatching { onReport(UUID.randomUUID().toString(), json) }
        runCatching { upload(json) }
    }

    private fun upload(json: String) {
        val body = ByteArrayOutputStream().also { o -> GZIPOutputStream(o).use { it.write(json.toByteArray()) } }.toByteArray()
        val upload = Upload()
        val worker =
            Thread({
                uploadOnThread.set(upload)
                runCatching { transport(POSTHOG_CRASH_ENDPOINT, body) }
            }, "posthog-crash-upload")
        worker.isDaemon = true
        worker.start()
        runCatching { worker.join(CRASH_UPLOAD_TIMEOUT_MS) }.onFailure { Thread.currentThread().interrupt() }
        if (worker.isAlive) {
            upload.aborted = true
            runCatching { upload.connection?.disconnect() }
            worker.interrupt()
            runCatching { worker.join(1_000) }
        }
    }

    private fun buildPayload(throwable: Throwable): String {
        fun str(value: Any) = JsonPrimitive(value.toString()).toString()
        val properties =
            "\"\$process_person_profile\":false,\"\$geoip_disable\":true,\"app_release\":${str("$platform@$version")}," +
                "\"\$exception_type\":${str(throwable::class.java.name)},\"\$exception_message\":${str(scrubMessage(throwable.message))}," +
                "\"\$exception_stack_trace\":${str(stackTrace(throwable))}"
        val event = """{"event":"${'$'}exception","distinct_id":${str(UUID.randomUUID())},"properties":{$properties}}"""
        return """{"api_key":${str(POSTHOG_CRASH_API_KEY)},"batch":[$event]}"""
    }

    private fun scrubMessage(message: String?): String = message.orEmpty().replace(FILE_PATHS, "<path>").take(500)

    private fun stackTrace(throwable: Throwable): String =
        throwable.stackTrace.take(30).joinToString("\n") { f ->
            "${f.className}.${f.methodName}(${f.fileName ?: "Unknown Source"}:${if (f.lineNumber >= 0) f.lineNumber else "?"})"
        }
}

internal class Upload {
    @Volatile var aborted = false

    @Volatile var connection: HttpURLConnection? = null
}

internal fun postToPostHog(
    url: String,
    body: ByteArray,
    upload: Upload = uploadOnThread.get() ?: Upload(),
): Boolean =
    runCatching {
        val connection = URI(url).toURL().openConnection() as HttpURLConnection
        upload.connection = connection
        try {
            if (upload.aborted) return@runCatching false
            connection.apply {
                connectTimeout = CRASH_UPLOAD_TIMEOUT_MS.toInt()
                readTimeout = CRASH_UPLOAD_TIMEOUT_MS.toInt() * 3
                requestMethod = "POST"
                doOutput = true
                setRequestProperty("Content-Type", "application/json")
                setRequestProperty("Content-Encoding", "gzip")
            }
            connection.outputStream.use { it.write(body) }
            connection.responseCode in 200..299
        } finally {
            connection.disconnect()
        }
    }.getOrDefault(false)
