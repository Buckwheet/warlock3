package warlockfe.warlock3.app

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.KSerializer
import kotlinx.serialization.SerializationException
import kotlinx.serialization.descriptors.SerialDescriptor
import kotlinx.serialization.descriptors.buildClassSerialDescriptor
import kotlinx.serialization.descriptors.element
import kotlinx.serialization.encoding.CompositeDecoder
import kotlinx.serialization.encoding.Decoder
import kotlinx.serialization.encoding.Encoder
import kotlinx.serialization.encoding.decodeStructure
import kotlinx.serialization.encoding.encodeStructure
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import java.io.File

/** Granular opt-ins for local telemetry. Every category stays off until the user enables it. */
data class TelemetryPreferences(
    val performanceMetrics: Boolean = false,
    val interactionTiming: Boolean = false,
    val systemProfile: Boolean = false,
    val attachDiagnostics: Boolean = false,
)

/**
 * Persists [TelemetryPreferences] as JSON beside the other app config. A missing, unreadable or
 * malformed file (including corrupt JSON, unknown fields or non-boolean flags) reads as the
 * all-off defaults so telemetry never starts on its own.
 */
class TelemetryPreferencesStore(
    configDir: File,
) {
    private val file = File(configDir, "telemetry-preferences.json")
    internal val lock = Any()
    private val state = MutableStateFlow(load())

    @Volatile
    internal var performanceConsentRevision: Long = 0L
        private set

    val preferences: StateFlow<TelemetryPreferences> = state.asStateFlow()

    fun update(transform: (TelemetryPreferences) -> TelemetryPreferences) {
        synchronized(lock) {
            val previous = state.value
            val next = transform(previous)
            writeAtomically(file, Json.encodeToString(Serializer, next))
            if (next.performanceMetrics != previous.performanceMetrics) performanceConsentRevision++
            state.value = next
        }
    }

    private fun load(): TelemetryPreferences {
        if (!file.isFile) return TelemetryPreferences()
        return runCatching {
            val text = file.readText()
            // Parse strictly first so missing separators cannot slip past the streaming decoder.
            if (Json.parseToJsonElement(text) !is JsonObject) throw SerializationException("telemetry preferences must be an object")
            Json.decodeFromString(Serializer, text)
        }.getOrElse { TelemetryPreferences() }
    }

    /** Validates every JSON occurrence in stream order before duplicate keys can collapse an invalid token. */
    private object Serializer : KSerializer<TelemetryPreferences> {
        private val names = listOf("performanceMetrics", "interactionTiming", "systemProfile", "attachDiagnostics")
        override val descriptor: SerialDescriptor =
            buildClassSerialDescriptor("TelemetryPreferences") { names.forEach { element<Boolean>(it, isOptional = true) } }

        override fun serialize(
            encoder: Encoder,
            value: TelemetryPreferences,
        ) {
            val flags = booleanArrayOf(value.performanceMetrics, value.interactionTiming, value.systemProfile, value.attachDiagnostics)
            encoder.encodeStructure(descriptor) { flags.forEachIndexed { i, v -> encodeBooleanElement(descriptor, i, v) } }
        }

        override fun deserialize(decoder: Decoder): TelemetryPreferences =
            decoder.decodeStructure(descriptor) {
                val flags = BooleanArray(4)
                val seen = BooleanArray(4)
                while (true) {
                    val i = decodeElementIndex(descriptor)
                    if (i == CompositeDecoder.DECODE_DONE) break
                    if (seen[i]) throw SerializationException("duplicate telemetry field")
                    seen[i] = true
                    val prim = decodeSerializableElement(descriptor, i, JsonElement.serializer()) as? JsonPrimitive
                    if (prim == null || prim.isString || (prim.content != "true" && prim.content != "false")) {
                        throw SerializationException("telemetry flag is not a JSON boolean")
                    }
                    flags[i] = prim.content == "true"
                }
                TelemetryPreferences(flags[0], flags[1], flags[2], flags[3])
            }
    }
}
