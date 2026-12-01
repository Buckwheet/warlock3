package warlockfe.warlock3.app

internal const val MS_PER_HOUR = 3_600_000.0

internal data class Fit(
    val slope: Double,
    val rSquared: Double,
)

/** Null when fewer than two points or all x are equal. R-squared is 0.0 for a constant y (no trend). */
internal fun leastSquares(
    xs: DoubleArray,
    ys: DoubleArray,
): Fit? {
    // Centre on the means first: epoch-ms x values are about 1.7e12, and raw sums lose precision.
    val n = xs.size
    if (n < 2 || ys.size != n) return null
    val mx = xs.average()
    val my = ys.average()
    var sxx = 0.0
    var syy = 0.0
    var sxy = 0.0
    for (i in 0 until n) {
        val dx = xs[i] - mx
        val dy = ys[i] - my
        sxx += dx * dx
        syy += dy * dy
        sxy += dx * dy
    }
    if (sxx == 0.0) return null
    val r2 = if (syy == 0.0) 0.0 else sxy * sxy / (sxx * syy)
    return Fit(sxy / sxx, r2)
}

internal class TrendWindow(
    private val capacity: Int = AlertThresholds.GROWTH_WINDOW,
) {
    private val xs = ArrayDeque<Double>()
    private val ys = ArrayDeque<Double>()

    val size: Int get() = xs.size

    fun add(
        x: Double,
        y: Double,
    ) {
        xs.addLast(x)
        ys.addLast(y)
        while (xs.size > capacity) {
            xs.removeFirst()
            ys.removeFirst()
        }
    }

    fun first(): Double? = ys.firstOrNull()

    fun last(): Double? = ys.lastOrNull()

    /** Epoch-ms span from the oldest retained point to the newest. 0.0 with fewer than two points. */
    fun spanMs(): Double = if (xs.size < 2) 0.0 else xs.last() - xs.first()

    fun fit(): Fit? = leastSquares(xs.toDoubleArray(), ys.toDoubleArray())

    fun clear() {
        xs.clear()
        ys.clear()
    }
}
