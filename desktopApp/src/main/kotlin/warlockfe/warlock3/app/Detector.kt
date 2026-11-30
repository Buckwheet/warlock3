package warlockfe.warlock3.app

import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

internal data class DetectorInput(
    val sampleSeq: Long,            // seq of the samples.jsonl line this sample wrote
    val tsEpochMs: Long,
    val intervalMs: Long,
    val body: JsonObject,          // the sample body (TelemetrySink.kt:85-101), without metrics
    val metrics: JsonObject,       // registry.snapshotJson() for this sample
    val counters: JsonObject,      // telemetryCounters() for this sample
)

/** Null when the key is missing, JSON null, or not a number. Null means "cannot read", never 0. */
internal fun JsonObject?.number(key: String): Double? = (this?.get(key) as? JsonPrimitive)?.content?.toDoubleOrNull()

internal data class Verdict(val bad: Boolean, val severity: AlertSeverity, val evidence: JsonObject, val suggestion: String)

internal interface Detector {
    val code: String
    /** Null means "cannot judge this sample": the gate does not move. Must not throw. */
    fun judge(input: DetectorInput): Verdict?
    fun reset() {}
}
