@file:Suppress("ktlint:standard:function-signature")

package warlockfe.warlock3.app

internal const val CRASH_FLUSH_TIMEOUT_MS = 3_000L

internal class DesktopCrashGuard(
    @Volatile var reportCrash: (Throwable, Long) -> Unit = { _, _ -> },
    @Volatile var endSession: (Long) -> Unit = {},
) : Thread.UncaughtExceptionHandler {
    private var prev: Thread.UncaughtExceptionHandler? = null

    fun handle(error: Throwable) {
        val deadlineNs = System.nanoTime() + CRASH_FLUSH_TIMEOUT_MS * 1_000_000L
        runCatching { reportCrash(error, ((deadlineNs - System.nanoTime()) / 1_000_000L).coerceAtLeast(0L)) }
        runCatching { endSession(((deadlineNs - System.nanoTime()) / 1_000_000L).coerceAtLeast(0L)) }
    }

    @Synchronized fun start() {
        if (Thread.getDefaultUncaughtExceptionHandler() === this) return
        prev = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler(this)
    }

    @Synchronized fun stop() {
        if (Thread.getDefaultUncaughtExceptionHandler() === this) Thread.setDefaultUncaughtExceptionHandler(prev)
    }

    override fun uncaughtException(thread: Thread, error: Throwable) = handle(error).also { error.printStackTrace() }
}
