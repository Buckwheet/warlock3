package warlockfe.warlock3.app

import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonPrimitive
import java.util.concurrent.atomic.AtomicLong

internal const val MAX_METRIC_SERIES = 500 // ASSUMED default from issue #16 decision 5

/** name, then sorted tags: `tab.lines{tab=Bob}`. Same tags, same series. */
internal fun seriesKey(
    name: String,
    tags: Map<String, String>,
): String = if (tags.isEmpty()) name else tags.toSortedMap().entries.joinToString(",", "$name{", "}") { "${it.key}=${it.value}" }

/**
 * Readers run on the sampler thread under the CSV lock, once per sample. They must not block and
 * must not call back into the registry. A reader that throws reads as JSON null.
 */
internal class MetricRegistry(
    private val maxSeries: Int = MAX_METRIC_SERIES,
) {
    val droppedSeries = AtomicLong(0) // telemetryDroppedSeries
    private val lock = Any()
    private val gauges = LinkedHashMap<String, () -> JsonElement?>()
    private val counters = LinkedHashMap<String, AtomicLong>()

    fun gauge(
        name: String,
        tags: Map<String, String> = emptyMap(),
        value: () -> Double?,
    ) = jsonGauge(name, tags) { value().toTelemetryJson() }

    fun jsonGauge(
        name: String,
        tags: Map<String, String> = emptyMap(),
        value: () -> JsonElement?,
    ) {
        synchronized(lock) {
            val key = seriesKey(name, tags)
            // Re-registering an existing key replaces its reader and is not a new series.
            if (key in gauges || admit()) gauges[key] = value
        }
    }

    /** Overflow returns a detached counter, so the caller's increments never throw. */
    fun counter(
        name: String,
        tags: Map<String, String> = emptyMap(),
    ): AtomicLong =
        synchronized(lock) {
            val key = seriesKey(name, tags)
            counters[key] ?: if (admit()) AtomicLong(0).also { counters[key] = it } else AtomicLong(0)
        }

    // Caller holds [lock].
    private fun admit(): Boolean {
        if (gauges.size + counters.size < maxSeries) return true
        droppedSeries.incrementAndGet()
        return false
    }

    /** Current values by series key. Readers run outside [lock]; a throwing reader reads as null. */
    internal fun read(): Map<String, JsonElement?> {
        val (g, c) = synchronized(lock) { gauges.entries.map { it.key to it.value } to counters.entries.map { it.key to it.value.get() } }
        return g.associate { (k, v) -> k to (runCatching { v() }.getOrNull() ?: JsonNull) } +
            c.associate { (k, v) -> k to JsonPrimitive(v) }
    }
}
