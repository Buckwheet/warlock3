package warlockfe.warlock3.app

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class TrendFitTest {
    @Test
    fun `a perfect ramp has slope 2 and R-squared 1`() {
        val xs = DoubleArray(10) { it.toDouble() }
        val ys = DoubleArray(10) { 2.0 * it + 1.0 }
        val fit = leastSquares(xs, ys)!!
        assertEquals(2.0, fit.slope, 1e-9)
        assertEquals(1.0, fit.rSquared, 1e-9)
    }

    @Test
    fun `a constant series has slope 0 and R-squared 0`() {
        val xs = doubleArrayOf(0.0, 1.0, 2.0, 3.0)
        val ys = doubleArrayOf(5.0, 5.0, 5.0, 5.0)
        val fit = leastSquares(xs, ys)!!
        assertEquals(0.0, fit.slope, 1e-12)
        assertEquals(0.0, fit.rSquared, 1e-12)
    }

    @Test
    fun `an alternating series has R-squared below the growth floor`() {
        val xs = DoubleArray(10) { it.toDouble() }
        val ys = DoubleArray(10) { if (it % 2 == 0) 0.0 else 10.0 }
        val fit = leastSquares(xs, ys)!!
        assertTrue(fit.rSquared < AlertThresholds.GROWTH_MIN_R2, "rSquared ${fit.rSquared} should be below floor")
    }

    @Test
    fun `fewer than two points or equal x give no fit`() {
        assertNull(leastSquares(doubleArrayOf(1.0), doubleArrayOf(2.0)))
        assertNull(leastSquares(doubleArrayOf(3.0, 3.0, 3.0), doubleArrayOf(1.0, 2.0, 3.0)))
    }

    @Test
    fun `a ramp on epoch-millisecond x still gives slope 2`() {
        val base = 1.7e12
        val xs = DoubleArray(10) { base + 5000.0 * it }
        val ys = DoubleArray(10) { 2e-6 * (xs[it] - base) }
        val fit = leastSquares(xs, ys)!!
        assertEquals(2e-6, fit.slope, 2e-6 * 1e-12)
    }

    @Test
    fun `a fit with exactly two points returns the line's slope`() {
        val fit = leastSquares(doubleArrayOf(0.0, 1.0), doubleArrayOf(0.0, 2.0))!!
        assertEquals(2.0, fit.slope, 1e-9)
    }

    @Test
    fun `the window keeps only its capacity, oldest dropped`() {
        val window = TrendWindow(3)
        val ys = listOf(1.0, 2.0, 3.0, 4.0, 5.0)
        ys.forEachIndexed { i, y -> window.add(i.toDouble(), y) }
        assertEquals(3, window.size)
        assertEquals(3.0, window.first())
        assertEquals(5.0, window.last())
    }

    @Test
    fun `the span is the newest minus the oldest retained timestamp`() {
        val window = TrendWindow(3)
        window.add(0.0, 1.0)
        window.add(10.0, 2.0)
        window.add(20.0, 3.0)
        window.add(30.0, 4.0)
        assertEquals(20.0, window.spanMs())
    }

    @Test
    fun `a window of two points spans their difference`() {
        val window = TrendWindow(3)
        window.add(5.0, 1.0)
        window.add(12.0, 2.0)
        assertEquals(7.0, window.spanMs())
    }

    @Test
    fun `a window of one point has span 0`() {
        val window = TrendWindow(3)
        window.add(5.0, 1.0)
        assertEquals(0.0, window.spanMs())
    }

    @Test
    fun `the ticket's ASSUMED floors and window sizes are pinned`() {
        assertEquals(20.0, AlertThresholds.LEAK_MIN_RISE_MB)
        assertEquals(600_000L, AlertThresholds.GROWTH_MIN_SPAN_MS)
        assertEquals(180, AlertThresholds.LEAK_WINDOW_SAMPLES)
        assertEquals(20.0, AlertThresholds.THREADS_MIN_RISE)
        assertEquals(600_000L, AlertThresholds.GROWTH_MIN_SPAN_MS)
        assertEquals(180, AlertThresholds.THREADS_WINDOW_SAMPLES)
    }
}
