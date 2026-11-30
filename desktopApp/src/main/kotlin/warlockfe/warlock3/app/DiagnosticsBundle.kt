package warlockfe.warlock3.app

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.io.File

internal const val HISTOGRAM_UNAVAILABLE =
    "class histogram unavailable: the DiagnosticCommand MBean cannot be read on this runtime"

internal class BundleInput(
    val pid: Long,
    val run: Long,
    val trigger: String, // an alert code, or "manual"
    val tsEpochMs: Long,
    val metrics: JsonElement,
    val alerts: List<TelemetryAlert>,
)

/** Writes one bundle directory under [diagDir] and returns its name. Never a heap dump. */
internal fun writeDiagnosticsBundle(
    diagDir: File,
    input: BundleInput,
    histogram: HistogramSource,
    threads: ThreadDumpSource,
): String {
    val base = "%013d-%s".format(input.tsEpochMs, input.trigger)
    var name = base
    var n = 2
    while (File(diagDir, name).exists()) name = "$base-${n++}" // same-ms captures keep both
    val dir = File(diagDir, name)
    val rows = histogram.read()?.let { parseClassHistogram(it) }
    writeAtomically(File(dir, "classes.txt"), if (rows == null) "$HISTOGRAM_UNAVAILABLE\n" else rows.joinToString("\n", postfix = "\n"))
    val dump = runCatching { threadDumpJson(threads.threads()) }.getOrNull()
    writeAtomically(File(dir, "threads.json"), (dump ?: JsonArray(emptyList())).toString())
    writeAtomically(File(dir, "metrics.json"), input.metrics.withSafeStrings().toString())
    writeAtomically(File(dir, "alerts.json"), JsonArray(input.alerts.map { it.toJson() }).toString())
    writeAtomically(
        File(dir, "manifest.json"),
        buildJsonObject {
            put("schemaVersion", 1)
            put("pid", input.pid)
            put("runId", input.run)
            put("trigger", input.trigger)
            put("tsEpochMs", input.tsEpochMs)
            put("classHistogram", if (rows == null) "unavailable" else "ok")
            put("threads", if (dump == null) "unavailable" else "ok")
        }.toString(),
    )
    return name
}
