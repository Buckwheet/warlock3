package warlockfe.warlock3.compose.util

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import warlockfe.warlock3.compose.crash.CrashReporter
import java.io.ByteArrayOutputStream
import java.net.HttpURLConnection
import java.net.URI
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.zip.GZIPOutputStream

internal const val POSTHOG_CRASH_ENDPOINT = "https://us.i.posthog.com/batch/"
internal const val POSTHOG_CRASH_API_KEY = "phc_snMgoDEM3dEDGLNwVw3yACAxjq5kNBcTr5SUSJXGWGS9"
internal const val CRASH_UPLOAD_TIMEOUT_MS = 5_000L

private const val MAX_MESSAGE_CHARS = 500
private const val MAX_STACK_FRAMES = 30

// Quoted paths first because they can contain spaces. Unquoted alternatives cover file URIs,
// Windows drives, UNC shares, absolute paths, and relative paths such as `private/secret.txt`.
private val FILE_PATHS =
    Regex(
        listOf(
            "\"[^\"<>\\r\\n]*[/\\\\][^\"<>\\r\\n]*\"",
            "'[^'<>\\r\\n]*[/\\\\][^'<>\\r\\n]*'",
            """file:(?://)?[^\s"'<>]+""",
            """[A-Za-z]:[\\/][^\s"'<>]*""",
            """\\\\[^\s"'<>]+""",
            """(?<![\w:])/[^\s"'<>]+""",
            """(?<![\w:/])[\w.~@+-]+(?:[\\/][\w.~@+-]+)+""",
        ).joinToString("|"),
    )

// The abort signal for the upload running on this thread, so the production transport can release
// its connection when the report's upload deadline expires.
private val uploadSignal = ThreadLocal<AbortSignal?>()

/**
 * Reports anonymous `$exception` events to our own PostHog project, with `"$platform@$version"` as
 * `app_release`. When [isRelease] is false [start] does nothing so dev builds never report.
 */
class SentryCrashReporter(
    private val platform: String,
    private val version: String,
    private val isRelease: Boolean,
    private val transport: (url: String, gzippedBody: ByteArray) -> Boolean = { url, body -> postToPostHog(url, body) },
) : CrashReporter {
    private val lock = Any()
    private var previous: Thread.UncaughtExceptionHandler? = null
    private var installed: CrashHandler? = null

    override fun start(onReport: (eventId: String, json: String) -> Unit) {
        if (!isRelease) return
        synchronized(lock) {
            if (installed != null) return
            val chain = Thread.getDefaultUncaughtExceptionHandler()
            val handler = CrashHandler(chain) { throwable -> report(throwable, onReport) }
            previous = chain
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
            // Retire even when another handler (performance telemetry) now wraps ours: a retained
            // reference must only forward to the previous handler, never report again.
            handler.retire()
            if (Thread.getDefaultUncaughtExceptionHandler() === handler) {
                Thread.setDefaultUncaughtExceptionHandler(chain)
            }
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
        runCatching { upload(json) }
    }

    /**
     * Upload off the crashing thread so an Android main-thread crash does not fail with
     * `NetworkOnMainThreadException`, but wait at most the single upload deadline. On expiry abort the
     * request and release its connection before the caller chains to the next handler.
     */
    private fun upload(json: String) {
        val body = gzip(json)
        val abort = AbortSignal()
        val finished = CountDownLatch(1)
        val worker =
            Thread({
                uploadSignal.set(abort)
                try {
                    runCatching { transport(POSTHOG_CRASH_ENDPOINT, body) }
                } finally {
                    uploadSignal.remove()
                    finished.countDown()
                }
            }, "posthog-crash-upload").apply {
                isDaemon = true
                start()
            }
        try {
            if (!finished.await(CRASH_UPLOAD_TIMEOUT_MS, TimeUnit.MILLISECONDS)) {
                abort.abort()
                worker.interrupt()
            }
        } catch (_: InterruptedException) {
            abort.abort()
            worker.interrupt()
            Thread.currentThread().interrupt()
        }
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

/**
 * Installed handler for one [start]/[stop] cycle. Retiring it makes any retained reference inert
 * while it still forwards to the handler that preceded it.
 */
private class CrashHandler(
    private val previous: Thread.UncaughtExceptionHandler?,
    private val onCrash: (Throwable) -> Unit,
) : Thread.UncaughtExceptionHandler {
    @Volatile
    private var active = true

    fun retire() {
        active = false
    }

    override fun uncaughtException(
        thread: Thread,
        throwable: Throwable,
    ) {
        if (active) {
            runCatching { onCrash(throwable) }
        }
        if (previous != null) {
            previous.uncaughtException(thread, throwable)
        } else {
            System.err.print("Exception in thread \"${thread.name}\" ")
            throwable.printStackTrace(System.err)
        }
    }
}

/** Cancellation signal shared between the report deadline and the production HTTP upload. */
internal class AbortSignal {
    private val lock = Any()
    private var aborted = false
    private val actions = mutableListOf<() -> Unit>()

    val isAborted: Boolean
        get() = synchronized(lock) { aborted }

    fun onAbort(action: () -> Unit) {
        val runNow =
            synchronized(lock) {
                if (aborted) {
                    true
                } else {
                    actions += action
                    false
                }
            }
        if (runNow) runCatching(action)
    }

    fun remove(action: () -> Unit) {
        synchronized(lock) { actions.remove(action) }
    }

    fun abort() {
        val pending =
            synchronized(lock) {
                if (aborted) return
                aborted = true
                actions.toList().also { actions.clear() }
            }
        pending.forEach { runCatching(it) }
    }
}

private fun gzip(text: String): ByteArray =
    ByteArrayOutputStream().also { out -> GZIPOutputStream(out).use { it.write(text.toByteArray(Charsets.UTF_8)) } }.toByteArray()

/**
 * Synchronous POST of the gzipped batch, bounded by [CRASH_UPLOAD_TIMEOUT_MS] and aborted through
 * [abort] (by default the upload running on this thread); false on any failure.
 */
internal fun postToPostHog(
    url: String,
    body: ByteArray,
    abort: AbortSignal? = uploadSignal.get(),
): Boolean =
    runCatching {
        val signal = abort ?: AbortSignal()
        if (signal.isAborted) return@runCatching false
        val connection = URI(url).toURL().openConnection() as HttpURLConnection
        val disconnect: () -> Unit = { runCatching { connection.disconnect() } }
        signal.onAbort(disconnect)
        try {
            if (signal.isAborted) return@runCatching false
            connection.apply {
                connectTimeout = CRASH_UPLOAD_TIMEOUT_MS.toInt()
                readTimeout = CRASH_UPLOAD_TIMEOUT_MS.toInt()
                requestMethod = "POST"
                doOutput = true
                setRequestProperty("Content-Type", "application/json")
                setRequestProperty("Content-Encoding", "gzip")
            }
            connection.outputStream.use { it.write(body) }
            if (signal.isAborted) return@runCatching false
            connection.responseCode in 200..299
        } finally {
            signal.remove(disconnect)
            disconnect()
        }
    }.getOrDefault(false)
