package warlockfe.warlock3.app

import dev.nucleusframework.core.runtime.NucleusApp
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.io.ByteArrayOutputStream
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Duration
import java.util.UUID
import java.util.zip.GZIPOutputStream

internal const val POSTHOG_HOST = "https://us.i.posthog.com"
internal const val POSTHOG_API_KEY = "phc_snMgoDEM3dEDGLNwVw3yACAxjq5kNBcTr5SUSJXGWGS9"
internal const val POSTHOG_BUG_REPORT_EVENT = "bug_report"

private val postHogHttpClient: HttpClient by lazy {
    HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).build()
}

private suspend fun defaultPostHogTransport(
    url: String,
    gzippedBody: ByteArray,
): Boolean =
    withContext(Dispatchers.IO) {
        runCatching {
            val request =
                HttpRequest
                    .newBuilder(URI.create(url))
                    .timeout(Duration.ofSeconds(15))
                    .header("Content-Type", "application/json")
                    .header("Content-Encoding", "gzip")
                    .POST(HttpRequest.BodyPublishers.ofByteArray(gzippedBody))
                    .build()
            postHogHttpClient.send(request, HttpResponse.BodyHandlers.discarding()).statusCode() in 200..299
        }.getOrDefault(false)
    }

private fun defaultAppRelease(): String = runCatching { NucleusApp.version }.getOrNull()?.takeIf { it.isNotBlank() } ?: "0.0.0-dev"

private fun systemProperty(
    key: String,
    fallback: String,
) = System.getProperty(key)?.takeIf { it.isNotBlank() } ?: fallback

/** Anonymous PostHog batch builder with a local copy and gzip upload; the distinct id is ephemeral per client. */
class PostHogTelemetryClient(
    private val ringBuffer: TelemetryBatchRingBuffer,
    private val preferences: () -> TelemetryPreferences,
    private val appRelease: String = defaultAppRelease(),
    private val host: String = POSTHOG_HOST,
    private val apiKey: String = POSTHOG_API_KEY,
    private val transport: suspend (url: String, gzippedBody: ByteArray) -> Boolean = ::defaultPostHogTransport,
    private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO),
) {
    private val distinctId: String = UUID.randomUUID().toString()
    private val lock = Any()
    private val uploadMutex = Mutex()
    private val pending = ArrayDeque<JsonObject>()
    private var consecutiveFailures = 0
    private var nextAttemptAtMs = 0L
    private val prettyJson = Json { prettyPrint = true }

    /** Records one interaction timing sample when the user opted into [TelemetryPreferences.interactionTiming]. */
    fun recordInteraction(
        name: String,
        durationMs: Double,
        itemCount: Int = 0,
    ) {
        val prefs = preferences()
        if (!prefs.interactionTiming) return
        val properties =
            buildJsonObject {
                put("\$process_person_profile", false)
                put("app_release", appRelease)
                put("name", name)
                put("duration_ms", durationMs.toTelemetryJson())
                put("item_count", itemCount)
                if (prefs.systemProfile) {
                    put("os_name", systemProperty("os.name", "unknown"))
                    put("renderer", systemProperty("org.jetbrains.skiko.renderer", "compose"))
                }
            }.withSafeStrings() as JsonObject
        enqueue("interaction_timing", properties)
    }

    /** Queues a bug report and starts an upload immediately; the summary itself is never filtered. */
    fun submitBugReport(
        summary: String,
        includeMetrics: Boolean = false,
        metricsJson: JsonElement? = null,
    ) {
        val base =
            buildJsonObject {
                put("\$process_person_profile", false)
                put("app_release", appRelease)
            }.withSafeStrings() as JsonObject
        val properties =
            buildJsonObject {
                base.forEach { (key, value) -> put(key, value) }
                put("summary", summary.trim().take(1000))
                if (includeMetrics && metricsJson != null) put("metrics", metricsJson.withSafeStrings())
            }
        enqueue(POSTHOG_BUG_REPORT_EVENT, properties)
        scheduleFlush(force = true)
    }

    /** Pretty-prints the queued events without sending or removing them. */
    fun previewNextPayload(): String =
        synchronized(lock) {
            prettyJson.encodeToString(JsonElement.serializer(), batchPayload(pending.toList()))
        }

    fun flushAsync(): Job = scheduleFlush(force = false)

    private fun enqueue(
        eventName: String,
        properties: JsonObject,
    ) {
        val event =
            buildJsonObject {
                put("event", eventName)
                put("distinct_id", distinctId)
                put("properties", properties)
            }
        synchronized(lock) {
            if (pending.size >= 1024) pending.removeFirst()
            pending.addLast(event)
        }
    }

    private fun batchPayload(events: List<JsonObject>): JsonObject =
        buildJsonObject {
            put("api_key", apiKey)
            put("batch", JsonArray(events))
        }

    private fun scheduleFlush(force: Boolean): Job = scope.launch { runCatching { flushOnce(force) } }

    private suspend fun flushOnce(force: Boolean) {
        uploadMutex.withLock {
            val events =
                synchronized(lock) {
                    if (pending.isEmpty()) return@withLock
                    if (!force && System.currentTimeMillis() < nextAttemptAtMs) return@withLock
                    pending.toList().also { pending.clear() }
                }
            val payload = batchPayload(events).toString()
            runCatching { ringBuffer.save("posthog-${System.currentTimeMillis()}", payload) }
            val gzipped = gzip(payload)
            val uploaded = runCatching { transport("${host.trimEnd('/')}/batch/", gzipped) }.getOrDefault(false)
            if (uploaded) {
                synchronized(lock) {
                    consecutiveFailures = 0
                    nextAttemptAtMs = 0L
                }
            } else {
                recordFailure()
            }
        }
    }

    private fun gzip(text: String): ByteArray =
        ByteArrayOutputStream().also { out -> GZIPOutputStream(out).use { it.write(text.toByteArray(Charsets.UTF_8)) } }.toByteArray()

    private fun recordFailure() {
        synchronized(lock) {
            val delay = (30_000L shl consecutiveFailures.coerceAtMost(6)).coerceAtMost(30 * 60_000L)
            consecutiveFailures = (consecutiveFailures + 1).coerceAtMost(16)
            nextAttemptAtMs = System.currentTimeMillis() + delay
        }
    }
}
