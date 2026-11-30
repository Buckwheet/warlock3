package warlockfe.warlock3.app

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import java.lang.management.ManagementFactory

internal const val DUMP_FRAMES = 16

internal data class DumpThread(
    val name: String?,
    val state: String,
    val cpuNanos: Long,
    val frames: List<String>, // "Class.method" only: no file names, no line numbers
)

internal fun interface ThreadDumpSource {
    fun threads(): List<DumpThread>
}

internal fun jdkThreadDumpSource(): ThreadDumpSource =
    ThreadDumpSource {
        val bean = ManagementFactory.getThreadMXBean()
        bean.dumpAllThreads(false, false).filterNotNull().map { info ->
            DumpThread(
                name = info.threadName,
                state = info.threadState.name,
                cpuNanos = if (bean.isThreadCpuTimeSupported) bean.getThreadCpuTime(info.threadId).coerceAtLeast(0L) else 0L,
                frames = info.stackTrace.take(DUMP_FRAMES).map { "${it.className}.${it.methodName}" },
            )
        }
    }

/** Largest CPU first. Names go through [safeName]; a null name shows as "unknown", as in ThreadCpuCollector.kt:34. */
internal fun threadDumpJson(threads: List<DumpThread>): JsonArray =
    JsonArray(
        threads.sortedByDescending { it.cpuNanos }.map { t ->
            buildJsonObject {
                put("name", t.name?.let { safeName(it) } ?: "unknown")
                put("state", t.state)
                put("cpuMs", (t.cpuNanos / 1_000_000.0).toTelemetryJson())
                putJsonArray("frames") { t.frames.forEach { add(JsonPrimitive(it)) } }
            }
        },
    )
