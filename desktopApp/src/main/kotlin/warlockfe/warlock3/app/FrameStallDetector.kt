package warlockfe.warlock3.app

// A gap at or above this is a stall; a shorter gap is a slow frame clock, not a stall.
internal const val FRAME_STALL_NANOS = 250_000_000L

/** One long gap between two frames. [stack] is empty when the gap ended before a capture. */
internal data class FrameStallEvent(
    val gapMs: Double,
    val focusedBefore: Boolean?,
    val focusedAfter: Boolean?,
    val stack: List<String> = emptyList(),
    val stackAtMs: Double? = null,
)

/** Pure gap tracker: no threads, no Compose. [clock] is nanoTime. Guarded by [lock] because slice 6 calls it from a second thread. */
internal class FrameStallDetector(
    private val clock: () -> Long,
) {
    private val lock = Any()
    private var lastFrameNanos: Long? = null
    private var lastFocused: Boolean? = null

    /** Closes the open gap, returns one event when it was at least [FRAME_STALL_NANOS], then starts the next gap. */
    fun onFrame(focused: Boolean?): FrameStallEvent? =
        synchronized(lock) {
            val now = clock()
            val last = lastFrameNanos
            val gap = if (last == null) 0L else now - last
            val event = if (last != null && gap >= FRAME_STALL_NANOS) FrameStallEvent(gap / 1_000_000.0, lastFocused, focused) else null
            lastFrameNanos = now
            lastFocused = focused
            event
        }
}
