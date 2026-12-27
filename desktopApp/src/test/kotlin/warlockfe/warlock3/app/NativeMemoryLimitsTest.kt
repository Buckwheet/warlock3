package warlockfe.warlock3.app

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class NativeMemoryLimitsTest {
    @Test
    fun `caps the Skia GPU resource cache when nothing was supplied`() {
        val properties = mutableMapOf<String, String>()
        assertTrue(applyNativeMemoryLimits(properties::get) { key, value -> properties[key] = value })
        assertEquals("64M", properties[GPU_RESOURCE_CACHE_LIMIT_PROPERTY])
    }

    @Test
    fun `keeps an explicit override`() {
        val properties = mutableMapOf(GPU_RESOURCE_CACHE_LIMIT_PROPERTY to "128M")
        assertFalse(applyNativeMemoryLimits(properties::get) { key, value -> properties[key] = value })
        assertEquals("128M", properties[GPU_RESOURCE_CACHE_LIMIT_PROPERTY])
    }
}
