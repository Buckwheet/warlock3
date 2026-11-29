package warlockfe.warlock3.app

import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.time.Instant

internal const val TELEMETRY_SCHEMA_VERSION = 1

/** One JSON object per line. Header keys come first; a body key with the same name is ignored. */
internal fun telemetryLine(
    pid: Long,
    runId: Long,
    seq: Long,
    epochMs: Long,
    body: JsonObject,
): String {
    val header =
        buildJsonObject {
            put("schemaVersion", TELEMETRY_SCHEMA_VERSION)
            put("pid", pid)
            put("runId", runId)
            put("seq", seq)
            put("tsEpochMs", epochMs)
            put("tsIso", Instant.ofEpochMilli(epochMs).toString())
        }
    return JsonObject(header + body.filterKeys { it !in header.keys }).toString()
}

/** NaN and infinities are not JSON; they become null, never a bare NaN token. */
internal fun Double.toTelemetryJson(): JsonElement = if (isFinite()) JsonPrimitive(this) else JsonNull

/** Null stays a JSON null under its key: "not available" is never written as 0. */
internal fun Number?.toTelemetryJson(): JsonElement = this?.let { JsonPrimitive(it) } ?: JsonNull
