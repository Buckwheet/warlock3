package warlockfe.warlock3.app

import kotlin.test.Test
import kotlin.test.assertEquals

class DiagnosticsRateLimiterTest {
    @Test
    fun `the first capture of a code is allowed`() {
        var now = 1_000L
        val limiter = DiagnosticsRateLimiter(clock = { now })
        assertEquals(DiagRefusal.NONE, limiter.check("LEAK_SUSPECT", manual = false))
    }

    @Test
    fun `the same code is refused inside the cooldown`() {
        var now = 1_000L
        val limiter = DiagnosticsRateLimiter(clock = { now })
        assertEquals(DiagRefusal.NONE, limiter.check("LEAK_SUSPECT", manual = false))
        now += AlertThresholds.DIAG_COOLDOWN_MS - 1
        assertEquals(DiagRefusal.COOLDOWN, limiter.check("LEAK_SUSPECT", manual = false))
    }

    @Test
    fun `the same code is allowed exactly at the cooldown boundary`() {
        var now = 1_000L
        val limiter = DiagnosticsRateLimiter(clock = { now })
        assertEquals(DiagRefusal.NONE, limiter.check("LEAK_SUSPECT", manual = false))
        now += AlertThresholds.DIAG_COOLDOWN_MS
        assertEquals(DiagRefusal.NONE, limiter.check("LEAK_SUSPECT", manual = false))
    }

    @Test
    fun `other codes are not held by one code's cooldown`() {
        var now = 1_000L
        val limiter = DiagnosticsRateLimiter(clock = { now })
        assertEquals(DiagRefusal.NONE, limiter.check("LEAK_SUSPECT", manual = false))
        assertEquals(DiagRefusal.NONE, limiter.check("OFFHEAP_GROWTH", manual = false))
    }

    @Test
    fun `the 12th capture is allowed and the 13th is refused by the session cap`() {
        var now = 1_000L
        val limiter = DiagnosticsRateLimiter(clock = { now })
        for (i in 1..12) {
            assertEquals(DiagRefusal.NONE, limiter.check("CODE_$i", manual = false))
        }
        assertEquals(DiagRefusal.SESSION_CAP, limiter.check("CODE_13", manual = false))
    }

    @Test
    fun `a manual capture ignores the per-code cooldown`() {
        var now = 1_000L
        val limiter = DiagnosticsRateLimiter(clock = { now })
        assertEquals(DiagRefusal.NONE, limiter.check("LEAK_SUSPECT", manual = false))
        assertEquals(DiagRefusal.NONE, limiter.check("LEAK_SUSPECT", manual = true))
    }

    @Test
    fun `a manual capture still counts toward the session cap`() {
        var now = 1_000L
        val limiter = DiagnosticsRateLimiter(clock = { now })
        for (i in 1..12) {
            assertEquals(DiagRefusal.NONE, limiter.check("CODE_$i", manual = true))
        }
        assertEquals(DiagRefusal.SESSION_CAP, limiter.check("CODE_13", manual = true))
    }

    @Test
    fun `a refused capture does not consume a session slot`() {
        var now = 1_000L
        val limiter = DiagnosticsRateLimiter(clock = { now })
        assertEquals(DiagRefusal.NONE, limiter.check("LEAK_SUSPECT", manual = false))
        // refused (cooldown) — must not consume a slot
        assertEquals(DiagRefusal.COOLDOWN, limiter.check("LEAK_SUSPECT", manual = false))
        for (i in 1..11) {
            assertEquals(DiagRefusal.NONE, limiter.check("CODE_$i", manual = false))
        }
        assertEquals(DiagRefusal.SESSION_CAP, limiter.check("CODE_13", manual = false))
    }

    @Test
    fun `resetSession clears the count and the cooldowns`() {
        var now = 1_000L
        val limiter = DiagnosticsRateLimiter(clock = { now })
        for (i in 1..12) {
            assertEquals(DiagRefusal.NONE, limiter.check("CODE_$i", manual = false))
        }
        limiter.resetSession()
        assertEquals(DiagRefusal.NONE, limiter.check("CODE_1", manual = false))
    }
}
