@file:Suppress("ktlint:standard:function-signature")

package warlockfe.warlock3.app

import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

internal const val CRASH_FLUSH_TIMEOUT_MS = 3_000L

internal class DesktopCrashGuard(
    @Volatile var reportCrash: (Throwable, Long) -> Unit = { _, _ -> },
    @Volatile var endSession: (Long) -> Unit = {},
) : Thread.UncaughtExceptionHandler {
    private var prev: Thread.UncaughtExceptionHandler? = null
    private val lock = ReentrantLock()
    private val idle = lock.newCondition()
    private var inFlight = 0
    private var crashed = false
    private val handled = ArrayDeque<Throwable>()

    fun handle(error: Throwable) {
        lock.withLock {
            if (handled.any { it === error }) return
            if (handled.size >= 64) handled.removeFirst()
            handled.addLast(error)
            crashed = true
            inFlight++
        }
        try {
            val deadlineNs = System.nanoTime() + CRASH_FLUSH_TIMEOUT_MS * 1_000_000L
            runCatching { reportCrash(error, ((deadlineNs - System.nanoTime()) / 1_000_000L).coerceAtLeast(0L)) }
            runCatching { endSession(((deadlineNs - System.nanoTime()) / 1_000_000L).coerceAtLeast(0L)) }
        } finally {
            lock.withLock {
                inFlight--
                if (inFlight == 0) idle.signalAll()
            }
        }
    }

    fun awaitCrash(timeoutMs: Long = CRASH_FLUSH_TIMEOUT_MS): Boolean {
        val deadlineNs = System.nanoTime() + timeoutMs.coerceAtLeast(0L) * 1_000_000L
        lock.withLock {
            while (inFlight > 0) {
                val leftNs = deadlineNs - System.nanoTime()
                if (leftNs <= 0L) break
                runCatching { idle.awaitNanos(leftNs) }.onFailure { if (it is InterruptedException) Thread.currentThread().interrupt() }
                if (Thread.currentThread().isInterrupted) break
            }
            return crashed
        }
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
