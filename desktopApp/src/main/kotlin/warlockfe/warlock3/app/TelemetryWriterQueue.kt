package warlockfe.warlock3.app

import co.touchlab.kermit.Logger
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

internal const val QUEUE_CAPACITY = 1024

internal class TelemetryWriterQueue(
    private val capacity: Int = QUEUE_CAPACITY,
) {
    private val lock = Object()
    private val tasks = ArrayDeque<() -> Unit>()
    private var busy = false
    private val loggedError = AtomicBoolean(false)
    val dropped = AtomicLong(0)
    val errors = AtomicLong(0)
    private val overheadNanos = AtomicLong(0)

    init {
        Thread({ runLoop() }, "telemetry-writer").apply {
            isDaemon = true
            start()
        }
    }

    /** Never blocks. When full, the OLDEST queued task is removed and [dropped] is incremented. */
    fun offer(task: () -> Unit) {
        synchronized(lock) {
            if (tasks.size >= capacity) {
                tasks.removeFirst()
                dropped.incrementAndGet()
            }
            tasks.addLast(task)
            lock.notifyAll()
        }
    }

    /** Waits until the queue is empty and no task is running. Tests and shutdown only. */
    fun flush(timeoutMs: Long): Boolean =
        synchronized(lock) {
            val deadline = System.currentTimeMillis() + timeoutMs
            while (tasks.isNotEmpty() || busy) {
                val left = deadline - System.currentTimeMillis()
                if (left <= 0) return false
                lock.wait(left)
            }
            true
        }

    /** Writer time since the last call, in nanoseconds; used for telemetryOverheadMs. */
    fun takeOverheadNanos(): Long = overheadNanos.getAndSet(0)

    private fun runLoop() {
        while (true) {
            val task =
                synchronized(lock) {
                    while (tasks.isEmpty()) lock.wait()
                    busy = true
                    tasks.removeFirst()
                }
            val start = System.nanoTime()
            try {
                task()
            } catch (e: Throwable) {
                errors.incrementAndGet()
                if (loggedError.compareAndSet(false, true)) {
                    Logger.withTag("Telemetry").w(e) { "telemetry write failed; further failures are only counted" }
                }
            } finally {
                overheadNanos.addAndGet(System.nanoTime() - start)
                synchronized(lock) {
                    busy = false
                    lock.notifyAll()
                }
            }
        }
    }
}
