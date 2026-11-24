package warlockfe.warlock3.compose.util

import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * Writes the latest value it has been given, one write at a time.
 *
 * The pending value is read inside the lock rather than captured when the write was asked for, so a
 * write that queues behind another still stores the newest value and the last write to land can
 * never be a stale one. That is the failure this exists to rule out: for auto-saved state, two
 * writes that finish out of order leave the older version in the store with nothing to correct it,
 * and the user sees their most recent change quietly reverted.
 *
 * Nothing here replays a value once it has been written: a successful save clears it, so a later
 * flush cannot put an older value back over a newer one another owner stored in the meantime. A
 * failed save leaves it pending, so a flush still stores what the failed write dropped. The save
 * reports whether the value actually reached storage; a returned call is not evidence of a write,
 * because SQLite failures are reported to the user rather than thrown.
 */
internal class LatestValueWriter<T : Any>(
    private val save: suspend (T) -> Boolean,
) {
    private val mutex = Mutex()
    private var pending: T? = null

    /** Records [value] as the latest and writes it, waiting for any write already in flight. */
    suspend fun write(value: T): Boolean {
        pending = value
        return flush()
    }

    /** Writes the latest value, if one has been recorded; true when nothing is left unwritten. */
    suspend fun flush(): Boolean {
        mutex.withLock {
            val value = pending ?: return true
            // Keep the value a failure leaves behind: the store still holds the older version, and
            // nothing else will correct it unless a later flush retries.
            if (!save(value)) return false
            // Written: keep a newer value a queued write recorded meanwhile, but do not replay this
            // one on a later flush.
            if (pending === value) pending = null
            return true
        }
    }

    /**
     * Forgets the recorded value without writing it, for a caller that has just stored a current
     * value another way: replaying a pending one would be a replacing write over that decision.
     */
    suspend fun forgetPending() {
        mutex.withLock { pending = null }
    }
}
