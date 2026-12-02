package warlockfe.warlock3.app

import co.touchlab.kermit.Logger
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

internal const val QUEUE_CAPACITY = 1024

internal class TelemetryWriterQueue(
    private val capacity: Int = QUEUE_CAPACITY,
) {
    private val lock = ReentrantLock()
    private val notEmpty = lock.newCondition() // the writer parks here until work arrives
    private val idle = lock.newCondition() // flush parks here until the writer drains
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
        lock.withLock {
            if (tasks.size >= capacity) {
                tasks.removeFirst()
                dropped.incrementAndGet()
            }
            tasks.addLast(task)
            notEmpty.signal()
        }
    }

    /** Waits until the queue is empty and no task is running. Tests and shutdown only. */
    fun flush(timeoutMs: Long): Boolean =
        lock.withLock {
            val deadline = System.currentTimeMillis() + timeoutMs
            while (tasks.isNotEmpty() || busy) {
                val left = deadline - System.currentTimeMillis()
                if (left <= 0) return false
                idle.await(left, TimeUnit.MILLISECONDS)
            }
            true
        }

    /** Writer time since the last call, in nanoseconds; used for telemetryOverheadMs. */
    fun takeOverheadNanos(): Long = overheadNanos.getAndSet(0)

    private fun runLoop() {
        while (true) {
            val task =
                lock.withLock {
                    while (tasks.isEmpty()) notEmpty.await()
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
                lock.withLock {
                    busy = false
                    idle.signalAll()
                }
            }
        }
    }
}
