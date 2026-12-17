import warlockfe.warlock3.compose.ui.window.LineRenderCache
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull

class LineRenderCacheTest {
    @Test
    fun defaultCapacityIs128() {
        assertEquals(128, LineRenderCache.DEFAULT_MAX_ENTRIES)
    }

    @Test
    fun nonPositiveCapacityIsRejected() {
        assertFailsWith<IllegalArgumentException> { LineRenderCache<String, Int>(0) }
        assertFailsWith<IllegalArgumentException> { LineRenderCache<String, Int>(-1) }
    }

    @Test
    fun getOrPutComputesOnceOnMissAndReusesCachedValueOnHit() {
        val cache = LineRenderCache<String, String>()
        var computations = 0
        val compute = {
            computations++
            "value-$computations"
        }
        assertEquals("value-1", cache.getOrPut("key", compute))
        assertEquals("value-1", cache.getOrPut("key", compute))
        assertEquals(1, computations)
    }

    @Test
    fun evictsEldestEntriesBeyondDefaultCapacity() {
        val cache = LineRenderCache<Int, Int>()
        for (i in 0 until 300) {
            cache.put(i, i)
        }
        assertEquals(128, cache.size)
    }

    @Test
    fun accessMarksEntryAsMostRecentlyUsed() {
        val cache = LineRenderCache<String, String>(maxEntries = 3)
        cache.put("A", "a")
        cache.put("B", "b")
        cache.put("C", "c")
        assertEquals("a", cache.get("A"))
        cache.put("D", "d")
        assertEquals(3, cache.size)
        assertNull(cache.get("B"))
        assertNotNull(cache.get("A"))
        assertNotNull(cache.get("C"))
        assertNotNull(cache.get("D"))
    }

    @Test
    fun getOrPutCachesNullValuesAndSkipsRecompute() {
        val cache = LineRenderCache<String, String?>()
        var computations = 0
        val compute = {
            computations++
            null
        }
        assertNull(cache.getOrPut("key", compute))
        assertNull(cache.getOrPut("key", compute))
        assertEquals(1, computations)
        assertEquals(1, cache.size)
    }

    @Test
    fun clearResetsSizeAndForcesRecomputation() {
        val cache = LineRenderCache<String, Int>()
        cache.put("key", 1)
        assertEquals(1, cache.size)
        cache.clear()
        assertEquals(0, cache.size)
        var computations = 0
        val value =
            cache.getOrPut("key") {
                computations++
                2
            }
        assertEquals(2, value)
        assertEquals(1, computations)
    }
}
