package warlockfe.warlock3.scripting.wsl

import kotlin.test.Test
import kotlin.test.assertFails
import kotlin.test.assertFalse
import kotlin.test.assertSame
import kotlin.test.assertTrue

class RegexCacheTest {
    @Test
    fun sameSourceReturnsTheCachedRegex() {
        val cache = RegexCache(capacity = 2)
        val first = cache.get("a")
        assertSame(first, cache.get("a"))
    }

    @Test
    fun aNewSourceIsCompiledFreshForItsOwnPattern() {
        val cache = RegexCache(capacity = 2)
        val a = cache.get("a")
        val b = cache.get("b")
        assertFalse(a === b)
        assertTrue(b.pattern == "b")
    }

    @Test
    fun twoEntriesAreKept() {
        val cache = RegexCache(capacity = 2)
        val a = cache.get("a")
        cache.get("b")
        assertTrue(cache.size == 2)
        assertSame(a, cache.get("a"))
    }

    @Test
    fun theThirdEntryDropsTheOldest() {
        val cache = RegexCache(capacity = 2)
        val a = cache.get("a")
        cache.get("b")
        val c = cache.get("c")
        assertTrue(cache.size == 2)
        assertSame(c, cache.get("c"))
        assertFalse(cache.get("a") === a)
    }

    @Test
    fun anInvalidPatternThrowsAndCachesNothing() {
        val cache = RegexCache(capacity = 2)
        assertFails { cache.get("(") }
        assertTrue(cache.size == 0)
    }

    @Test
    fun aBusyLockCompilesWithoutCaching() {
        val cache = RegexCache(capacity = 2)
        cache.mutex.tryLock()
        try {
            assertTrue(cache.get("a").containsMatchIn("a"))
            assertTrue(cache.size == 0)
        } finally {
            cache.mutex.unlock()
        }
    }

    @Test
    fun containsreStillMatchesAndStillRejectsAPattern() {
        val yes = WslInfixOperator.CONTAINSRE.getValue(WslString("order 66"), WslString("[0-9]+"))
        assertTrue(yes.toBoolean())
        val no = WslInfixOperator.CONTAINSRE.getValue(WslString("no digits"), WslString("[0-9]+"))
        assertFalse(no.toBoolean())
        assertFails {
            WslInfixOperator.CONTAINSRE.getValue(WslString("x"), WslString("("))
        }
    }
}
