package warlockfe.warlock3.app

/** Every detector threshold, as named constants. All values are ASSUMED (issue #16 decision 7). */
internal object AlertThresholds {
    /** ASSUMED (issue #16 decision 7) */
    const val CLEAR_AFTER_SAMPLES = 2

    /** ASSUMED (issue #16 decision 7) */
    const val GROWTH_WINDOW = 20

    /** ASSUMED (issue #16 decision 7) */
    const val GROWTH_MIN_POINTS = 10

    /** ASSUMED (issue #16 decision 7) */
    const val GROWTH_MIN_R2 = 0.8

    /** ASSUMED (issue #16 decision 7) */
    const val LEAK_MIN_MB_PER_HOUR = 50.0

    /** ASSUMED (issue #16 decision 7) */
    const val OFFHEAP_MIN_MB_PER_HOUR = 50.0

    /** ASSUMED (issue #16 decision 7) */
    const val HANDLES_MIN_PER_HOUR = 60.0

    /** ASSUMED (issue #16 decision 7) */
    const val THREADS_MIN_PER_HOUR = 60.0

    /** ASSUMED (ticket #12) */
    const val LEAK_MIN_RISE_MB = 20.0

    /** ASSUMED (ticket #12) */
    const val GROWTH_MIN_SPAN_MS = 600_000L

    /** ASSUMED (ticket #12) */
    const val LEAK_WINDOW_SAMPLES = 180 // 15 minutes at TELEMETRY_INTERVAL_MS (5 s)

    /** ASSUMED (ticket #12) */
    const val THREADS_MIN_RISE = 20.0

    /** ASSUMED (ticket #12) */
    const val THREADS_WINDOW_SAMPLES = 180

    /** ASSUMED (issue #16 decision 7) */
    const val HEAP_NEAR_MAX_FRACTION = 0.9

    /** ASSUMED (issue #16 decision 7) */
    const val HEAP_CRITICAL_FRACTION = 0.95

    /** ASSUMED (issue #16 decision 7) */
    const val CPU_SUSTAINED_LOAD = 0.85

    /** ASSUMED (issue #16 decision 7) */
    const val SUSTAINED_INTERVALS = 3

    /** ASSUMED (issue #16 decision 7) */
    const val GC_THRASH_PERCENT = 10.0

    /** ASSUMED (issue #16 decision 7) */
    const val PARSE_SLOW_P95_MS = 20.0

    /** ASSUMED (issue #16 decision 7) */
    const val THROUGHPUT_WINDOW = 10

    /** ASSUMED (issue #16 decision 7) */
    const val THROUGHPUT_FLOOR = 0.25

    /** ASSUMED (issue #16 decision 7) */
    const val STALL_BURST_PER_INTERVAL = 5

    /** ASSUMED (issue #16 decision 7) */
    const val UI_LAG_MS = 1000.0

    /** ASSUMED (issue #16 decision 7) */
    const val FRAME_BUDGET_MS = 250.0

    /** ASSUMED (issue #14): a frame gap longer than this means the window was not drawing, so it is idle, not a stall */
    const val FRAME_IDLE_GAP_MS = 30_000L

    /** ASSUMED (issue #16): a frame gap this long gets its stack captured, before it is known to be a stall */
    const val FRAME_STALL_EARLY_CAPTURE_MS = 150L

    /** ASSUMED (issue #234): minimum spacing between stack captures, since walking every thread's stack safepoints the runtime */
    const val FRAME_STALL_CAPTURE_COOLDOWN_MS = 5_000L

    /** ASSUMED (issue #16 decision 7) */
    const val TELEMETRY_OVERHEAD_FRACTION = 0.01

    /** ASSUMED (issue #16 decision 9): one capture per alert code per 30 minutes */
    const val DIAG_COOLDOWN_MS = 30L * 60 * 1000

    /** ASSUMED (issue #16 decision 9): captures per session (per run) */
    const val DIAG_PER_SESSION = 12

    /** ASSUMED (issue #16 decision 3): diag/ size cap */
    const val DIAG_DIR_MAX_BYTES = 64L * 1024 * 1024

    /** ASSUMED (issue #16 decision 9): classes kept from the histogram */
    const val DIAG_CLASS_TOP = 60
}
