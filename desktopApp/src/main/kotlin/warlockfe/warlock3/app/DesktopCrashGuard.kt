package warlockfe.warlock3.app

internal const val CRASH_FLUSH_TIMEOUT_MS = 3_000L

internal class DesktopCrashGuard : Thread.UncaughtExceptionHandler {
    @Volatile var reportCrash: (Throwable, Long) -> Unit = { _, _ -> }

    @Volatile var endSession: (Long) -> Unit = {}
    private var previous: Thread.UncaughtExceptionHandler? = null
    private var installed = false

    fun handle(error: Throwable) {
        val deadlineNs = System.nanoTime() + CRASH_FLUSH_TIMEOUT_MS * 1_000_000L
        runCatching { reportCrash(error, ((deadlineNs - System.nanoTime()) / 1_000_000L).coerceAtLeast(0L)) }
        runCatching { endSession(((deadlineNs - System.nanoTime()) / 1_000_000L).coerceAtLeast(0L)) }
    }

    @Synchronized
    fun start() {
        if (installed) return
        previous = Thread.getDefaultUncaughtExceptionHandler()
        installed = true
        Thread.setDefaultUncaughtExceptionHandler(this)
    }

    @Synchronized
    fun stop() {
        if (!installed) return
        installed = false
        if (Thread.getDefaultUncaughtExceptionHandler() === this) Thread.setDefaultUncaughtExceptionHandler(previous)
    }

    override fun uncaughtException(
        thread: Thread,
        error: Throwable,
    ) {
        handle(error)
        val chain = synchronized(this) { previous }
        if (chain != null) {
            chain.uncaughtException(thread, error)
        } else {
            System.err.print("Exception in thread \"${thread.name}\" ")
            error.printStackTrace(System.err)
        }
    }
}
