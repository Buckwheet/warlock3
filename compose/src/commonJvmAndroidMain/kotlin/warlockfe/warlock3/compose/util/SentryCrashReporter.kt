package warlockfe.warlock3.compose.util

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import warlockfe.warlock3.compose.crash.CrashReporter
import java.io.ByteArrayOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.util.UUID
import java.util.zip.GZIPOutputStream

internal const val POSTHOG_CRASH_ENDPOINT = "https://us.i.posthog.com/batch/"
internal const val POSTHOG_CRASH_API_KEY = "phc_snMgoDEM3dEDGLNwVw3yACAxjq5kNBcTr5SUSJXGWGS9"

private const val MAX_MESSAGE_CHARS = 500
private const val MAX_STACK_FRAMES = 30
private const val UPLOAD_TIMEOUT_MS = 5_000

private val FILE_PATHS =
    Regex("""file:(?://)?[^\s"'<>]+|[A-Za-z]:[\\/][^\s"'<>]+|\\\\[^\s"'<>]+|(?<![\w:/])/[^\s"'<>]+""")

/**
 * Reports anonymous `$exception` events to our own PostHog project, with `"$platform@$version"` as
 * `app_release`. When [isRelease] is false [start] does nothing so dev builds never report.
 */
class SentryCrashReporter(
    private val platform: String,
    private val version: String,
    private val isRelease: Boolean,
    private val transport: (url: String, gzippedBody: ByteArray) -> Boolean = ::postToPostHog,
) : CrashReporter {
    private val lock = Any()
    private var previous: Thread.UncaughtExceptionHandler? = null
    private var installed: Thread.UncaughtExceptionHandler? = null

    override fun start(onReport: (eventId: String, json: String) -> Unit) {
        if (!isRelease) return
        synchronized(lock) {
            if (installed != null) return
            val chain = Thread.getDefaultUncaughtExceptionHandler()
            previous = chain
            val handler =
                Thread.UncaughtExceptionHandler { thread, throwable ->
                    report(throwable, onReport)
                    if (chain != null) chain.uncaughtException(thread, throwable) else throwable.printStackTrace()
                }
            installed = handler
            Thread.setDefaultUncaughtExceptionHandler(handler)
        }
    }

    override fun stop() {
        if (!isRelease) return
        synchronized(lock) {
            val handler = installed ?: return
            installed = null
            val chain = previous
            previous = null
            if (Thread.getDefaultUncaughtExceptionHandler() === handler) Thread.setDefaultUncaughtExceptionHandler(chain)
        }
    }

    /** Build the report for the local copy, then upload it — best effort, never throws. */
    internal fun report(
        error: Throwable,
        onReport: (String, String) -> Unit,
    ) {
        val eventId = UUID.randomUUID().toString()
        val json = buildPayload(error).toString()
        runCatching { onReport(eventId, json) }
        runCatching { transport(POSTHOG_CRASH_ENDPOINT, gzip(json)) }
    }

    private fun buildPayload(throwable: Throwable): JsonObject {
        val properties =
            mapOf(
                "\$process_person_profile" to JsonPrimitive(false),
                "\$geoip_disable" to JsonPrimitive(true),
                "app_release" to JsonPrimitive("$platform@$version"),
                "\$exception_type" to JsonPrimitive(throwable::class.java.name),
                "\$exception_message" to JsonPrimitive(scrubMessage(throwable.message)),
                "\$exception_stack_trace" to JsonPrimitive(stackTrace(throwable)),
            )
        val event =
            JsonObject(
                mapOf(
                    "event" to JsonPrimitive("\$exception"),
                    "distinct_id" to JsonPrimitive(UUID.randomUUID().toString()),
                    "properties" to JsonObject(properties),
                ),
            )
        return JsonObject(mapOf("api_key" to JsonPrimitive(POSTHOG_CRASH_API_KEY), "batch" to JsonArray(listOf(event))))
    }

    private fun scrubMessage(message: String?): String = message.orEmpty().replace(FILE_PATHS, "<path>").take(MAX_MESSAGE_CHARS)

    private fun stackTrace(throwable: Throwable): String =
        throwable.stackTrace.take(MAX_STACK_FRAMES).joinToString("\n") { f ->
            "${f.className}.${f.methodName}(${f.fileName ?: "Unknown Source"}:${if (f.lineNumber >= 0) f.lineNumber else "?"})"
        }
}

private fun gzip(text: String): ByteArray =
    ByteArrayOutputStream().also { out -> GZIPOutputStream(out).use { it.write(text.toByteArray(Charsets.UTF_8)) } }.toByteArray()

/** Synchronous POST of the gzipped batch, bounded by [UPLOAD_TIMEOUT_MS]; false on any failure. */
private fun postToPostHog(
    url: String,
    body: ByteArray,
): Boolean =
    runCatching {
        val connection = URL(url).openConnection() as HttpURLConnection
        try {
            connection.apply {
                connectTimeout = UPLOAD_TIMEOUT_MS
                readTimeout = UPLOAD_TIMEOUT_MS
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
