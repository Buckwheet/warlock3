package warlockfe.warlock3.app

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class MetricHistogramTest {
    @Test
    fun `p50 p95 p99 are bucket upper bounds clamped to the max`() {
        val h = MetricHistogram()
        repeat(98) { h.record(1.0) }
        repeat(2) { h.record(100.0) }
        val s = h.drain()
        assertEquals(1.28, s.p50!!, 1e-9)
        assertNotEquals(100.0, s.p50)
    }

    @Test
    fun `an empty interval drains to count 0 and null percentiles`() {
        val s = MetricHistogram().drain()
        assertEquals(0, s.count)
        assertNull(s.p50)
        assertNull(s.p95)
        assertNull(s.p99)
        assertNull(s.min)
        assertNull(s.max)
    }

    @Test
    fun `drain resets the interval`() {
        val h = MetricHistogram()
        h.record(1.0)
        h.drain()
        assertEquals(0, h.drain().count)
    }

    @Test
    fun `a drained interval leaves no bucket counts behind for the next one`() {
        val h = MetricHistogram()
        h.record(1.0)
        h.drain()
        h.record(100.0)
        val s = h.drain()
        assertEquals(1, s.count)
        assertEquals(100.0, s.p50!!, 1e-9)
    }

    @Test
    fun `NaN negative and infinite values are ignored`() {
        val h = MetricHistogram()
        h.record(Double.NaN)
        h.record(-1.0)
        h.record(Double.POSITIVE_INFINITY)
        h.record(Double.NEGATIVE_INFINITY)
        h.record(1.0)
        assertEquals(1, h.drain().count)
    }

    @Test
    fun `a value beyond the last bound reports the max`() {
        val h = MetricHistogram()
        h.record(1e9)
        val s = h.drain()
        assertEquals(1e9, s.p99!!, 1e-6)
        assertEquals(1e9, s.max!!, 1e-6)
    }
}
