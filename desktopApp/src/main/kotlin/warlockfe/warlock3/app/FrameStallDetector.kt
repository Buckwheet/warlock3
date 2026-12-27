package warlockfe.warlock3.app

// A gap at or above this is a stall; a shorter gap is a slow frame clock, not a stall.
internal const val FRAME_STALL_NANOS = 250_000_000L

// Watchdog period while profiling is on: a handful of wakeups per second.
internal const val FRAME_STALL_POLL_MS = 50L

private const val MAX_STACK_FRAMES = 25

// The innermost main-thread frame while the process sits in the native event loop (issue #14). A suffix match,
// because framesOf gives package-qualified class names and the package is not verified in this repo.
private const val IDLE_LOOP_FRAME = "NativeTaoBridge.nativeRunBlocking"

/**
 * Shared capture limiter: a capture safepoints the runtime (getAllStackTraces for the main thread,
 * then two thread walks), so its cooldown spans every detector instance in the process (issue #234).
 * It also keeps the last main-thread idle classification so a throttled walk cannot turn a
 * native-loop idle gap into a stall.
 */
internal class FrameStallCaptureLimiter(
    private val cooldownNanos: Long = AlertThresholds.FRAME_STALL_CAPTURE_COOLDOWN_MS * 1_000_000L,
) {
    private var lastCaptureNanos: Long? = null
    private var mainIdle = false

    /** Reserves a capture if the cooldown has elapsed; the caller then walks the stacks and records their classification. */
    @Synchronized
    fun tryCapture(now: Long): Boolean {
        val last = lastCaptureNanos
        if (last != null && now - last < cooldownNanos) return false
        lastCaptureNanos = now
        return true
    }

    @Synchronized
    fun recordMainIdle(idle: Boolean) {
        mainIdle = idle
    }

    /** The last capture's classification, while its cooldown is what prevents a fresh walk. */
    @Synchronized
    fun isMainIdle(now: Long): Boolean {
        val last = lastCaptureNanos ?: return false
        return now - last < cooldownNanos && mainIdle
    }
}

/** One long gap between two frames. [stack] is empty when the gap ended before a capture. */
internal data class FrameStallEvent(
    val gapMs: Double,
    val focusedBefore: Boolean?,
    val focusedAfter: Boolean?,
    val stack: List<String> = emptyList(),
    val stackAtMs: Double? = null,
    val mainStack: List<String> = emptyList(),
    val stackThreadName: String? = null,
    val mainStackThreadName: String? = null,
)

/** Pure gap tracker: no threads, no Compose. [clock] is nanoTime. Guarded by [lock] because slice 6 calls it from a second thread. */
internal class FrameStallDetector(
    // The process main thread, sampled in the same capture as the frame thread; null when it cannot be found.
    private val mainThread: () -> Thread? = { null },
    // Called once, outside the lock, for a gap longer than AlertThresholds.FRAME_IDLE_GAP_MS. No event is emitted for it.
    private val onIdleGap: () -> Unit = {},
    // Shared across detector instances so a replaced effect still honors the process-wide capture cooldown.
    private val captureLimiter: FrameStallCaptureLimiter = FrameStallCaptureLimiter(),
    private val clock: () -> Long,
) {
    private val lock = Any()
    private var lastFrameNanos: Long? = null
    private var lastFocused: Boolean? = null
    private var uiThread: Thread? = null
    private var capturedAtNanos: Long? = null
    private var stack: List<String> = emptyList()
    private var mainStack: List<String> = emptyList()
    private var stackThreadName: String? = null
    private var mainStackThreadName: String? = null

    /** Called by the watchdog. Captures the stacks at most once per gap, once per shared cooldown, and only once the gap is at least [FRAME_STALL_NANOS]. */
    fun poll() {
        synchronized(lock) {
            val last = lastFrameNanos ?: return
            val thread = uiThread ?: return
            val now = clock()
            if (capturedAtNanos != null) return
            if (now - last < FRAME_STALL_NANOS) return
            if (!captureLimiter.tryCapture(now)) return
            val main = mainThread()
            stack = framesOf(thread)
            stackThreadName = thread.name
            mainStack = main?.let { framesOf(it) } ?: emptyList()
            mainStackThreadName = main?.name
            captureLimiter.recordMainIdle(mainStack.firstOrNull()?.endsWith(IDLE_LOOP_FRAME) == true)
            capturedAtNanos = now
        }
    }

    private fun framesOf(thread: Thread): List<String> = thread.stackTrace.take(MAX_STACK_FRAMES).map { "${it.className}.${it.methodName}" }

    /** Closes the open gap, returns one event when it was at least [FRAME_STALL_NANOS], then starts the next gap. */
    fun onFrame(
        uiThread: Thread,
        focused: Boolean?,
    ): FrameStallEvent? {
        var idle = false
        val event =
            synchronized(lock) {
                val now = clock()
                val last = lastFrameNanos
                val gap = if (last == null) 0L else now - last
                val mainIdle = captureLimiter.isMainIdle(now)
                val event =
                    if (last != null && (gap > AlertThresholds.FRAME_IDLE_GAP_MS * 1_000_000L || (gap >= FRAME_STALL_NANOS && mainIdle))) {
                        idle = true
                        null
                    } else if (last != null && gap >= FRAME_STALL_NANOS) {
                        val capturedAt = capturedAtNanos
                        FrameStallEvent(
                            gap / 1_000_000.0,
                            lastFocused,
                            focused,
                            stack,
                            capturedAt?.let { (it - last) / 1_000_000.0 },
                            mainStack = mainStack,
                            stackThreadName = stackThreadName,
                            mainStackThreadName = mainStackThreadName,
                        )
                    } else {
                        null
                    }
                this.uiThread = uiThread
                lastFrameNanos = now
                lastFocused = focused
                capturedAtNanos = null
                stack = emptyList()
                mainStack = emptyList()
                stackThreadName = null
                mainStackThreadName = null
                event
            }
        if (idle) onIdleGap()
        return event
    }
}
