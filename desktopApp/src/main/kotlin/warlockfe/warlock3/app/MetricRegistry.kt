package warlockfe.warlock3.app

import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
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
    private val histograms = LinkedHashMap<String, MetricHistogram>()
    private val capabilities = LinkedHashMap<String, Boolean>()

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

    fun histogram(
        name: String,
        tags: Map<String, String> = emptyMap(),
    ): MetricHistogram =
        synchronized(lock) {
            val key = seriesKey(name, tags)
            histograms[key] ?: if (admit()) MetricHistogram().also { histograms[key] = it } else MetricHistogram()
        }

    /** A collector declares whether the platform can read its metric. Shown as a flag, never as 0. */
    fun declareCapability(
        name: String,
        available: Boolean,
    ) = synchronized(lock) { capabilities[name] = available }

    internal fun capabilitiesJson(): JsonObject = synchronized(lock) { JsonObject(capabilities.mapValues { JsonPrimitive(it.value) }) }

    // Caller holds [lock].
    private fun admit(): Boolean {
        if (gauges.size + counters.size + histograms.size < maxSeries) return true
        droppedSeries.incrementAndGet()
        return false
    }

    /** One flat object: gauge/counter values, histogram summaries as objects, and telemetryDroppedSeries. Drains histograms: call once per sample. */
    internal fun snapshotJson(): JsonObject {
        val out = LinkedHashMap<String, JsonElement>()
        read().forEach { (k, v) -> out[k] = v ?: JsonNull }
        val hs = synchronized(lock) { histograms.entries.map { it.key to it.value } }
        hs.forEach { (k, h) -> out[k] = h.drain().toJson() }
        out["telemetryDroppedSeries"] = JsonPrimitive(droppedSeries.get())
        return JsonObject(out)
    }

    /** Current values by series key. Readers run outside [lock]; a throwing reader reads as null. */
    internal fun read(): Map<String, JsonElement?> {
        val (g, c) = synchronized(lock) { gauges.entries.map { it.key to it.value } to counters.entries.map { it.key to it.value.get() } }
        return g.associate { (k, v) -> k to (runCatching { v() }.getOrNull() ?: JsonNull) } +
            c.associate { (k, v) -> k to JsonPrimitive(v) }
    }
}

private fun HistogramSummary.toJson(): JsonObject =
    buildJsonObject {
        put("count", count)
        put("min", min.toTelemetryJson())
        put("p50", p50.toTelemetryJson())
        put("p95", p95.toTelemetryJson())
        put("p99", p99.toTelemetryJson())
        put("max", max.toTelemetryJson())
    }
