package warlockfe.warlock3.app

internal enum class DiagRefusal { NONE, COOLDOWN, SESSION_CAP }

/** Writer thread only. [check] records an allowed capture; a refused one records nothing. */
internal class DiagnosticsRateLimiter(
    private val clock: () -> Long = System::currentTimeMillis,
    private val cooldownMs: Long = AlertThresholds.DIAG_COOLDOWN_MS,
    private val perSession: Int = AlertThresholds.DIAG_PER_SESSION,
) {
    private val lastByCode = HashMap<String, Long>()
    private var count = 0

    fun check(
        code: String,
        manual: Boolean,
    ): DiagRefusal {
        if (count >= perSession) return DiagRefusal.SESSION_CAP
        val now = clock()
        val last = lastByCode[code]
        if (!manual && last != null && now - last < cooldownMs) return DiagRefusal.COOLDOWN
        lastByCode[code] = now
        count++
        return DiagRefusal.NONE
    }

    fun resetSession() {
        lastByCode.clear()
        count = 0
    }
}
