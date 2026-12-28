package warlockfe.warlock3.app

/**
 * Handles uncaught exceptions escaping the app shell or a background thread: reports them through
 * the crash reporter (a no-op until consented) and ends the telemetry session once so opted-in
 * events are synchronously flushed before the process dies. Always chains to the previous handler.
 */
internal class DesktopCrashGuard : Thread.UncaughtExceptionHandler {
    @Volatile private var reportCrash: (Throwable) -> Unit = {}

    @Volatile private var endSession: () -> Unit = {}
    private var previous: Thread.UncaughtExceptionHandler? = null
    private var installed = false

    fun attachCrashReporting(report: (Throwable) -> Unit) {
        reportCrash = report
    }

    fun attachTelemetry(end: () -> Unit) {
        endSession = end
    }

    fun handle(error: Throwable) {
        runCatching { reportCrash(error) }
        runCatching { endSession() }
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
