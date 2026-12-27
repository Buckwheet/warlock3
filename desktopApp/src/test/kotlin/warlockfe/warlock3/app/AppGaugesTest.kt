package warlockfe.warlock3.app

import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonPrimitive
import kotlin.test.Test
import kotlin.test.assertEquals

class AppGaugesTest {
    @Test
    fun `the cache reader's bytes appear as megabytes`() {
        val registry = MetricRegistry()
        registerAppGauges(registry, imageCacheBytes = { 1048576L }, openLoggers = { 2 })
        assertEquals(JsonPrimitive(1.0), registry.snapshotJson()["images.coilCacheMb"])
    }

    @Test
    fun `a null cache reading is JSON null, never 0`() {
        val registry = MetricRegistry()
        registerAppGauges(registry, imageCacheBytes = { null }, openLoggers = { 2 })
        val value = registry.snapshotJson()["images.coilCacheMb"]
        assertEquals(kotlinx.serialization.json.JsonNull, value)
        assertEquals(JsonPrimitive(2.0), registry.snapshotJson()["loggers.open"])
    }

    @Test
    fun `open loggers appear as a number`() {
        val registry = MetricRegistry()
        registerAppGauges(registry, imageCacheBytes = { null }, openLoggers = { 7 })
        assertEquals(JsonPrimitive(7.0), registry.snapshotJson()["loggers.open"])
    }

    @Test
    fun `both capabilities are declared`() {
        val registry = MetricRegistry()
        registerAppGauges(registry, imageCacheBytes = { null }, openLoggers = { 0 })
        assertEquals(JsonPrimitive(true), registry.capabilitiesJson()["imageCache"])
        assertEquals(JsonPrimitive(true), registry.capabilitiesJson()["openLoggers"])
    }

    @Test
    fun `caps the Skia GPU cache unless an explicit limit is set`() {
        val set = mutableMapOf<String, String>()
        applyNativeMemoryLimits(set::get) { key, value -> set[key] = value }
        assertEquals(mapOf(GPU_RESOURCE_CACHE_LIMIT_PROPERTY to "64M"), set)
        val kept = mutableMapOf(GPU_RESOURCE_CACHE_LIMIT_PROPERTY to "128M")
        applyNativeMemoryLimits(kept::get) { key, value -> kept[key] = value }
        assertEquals(mapOf(GPU_RESOURCE_CACHE_LIMIT_PROPERTY to "128M"), kept)
    }
}
