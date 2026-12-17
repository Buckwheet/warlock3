package warlockfe.warlock3.compose.ui.window

import kotlin.concurrent.atomics.AtomicBoolean
import kotlin.concurrent.atomics.ExperimentalAtomicApi

/**
 * A minimal mutual-exclusion lock usable from common code. Used to guard the stream's
 * [LineRenderCache], whose `LinkedHashMap` mutates on reads (LRU promotion) while the UI thread
 * reads rendered lines and the stream work queue clears the cache.
 *
 * Only brief cache map operations (get/put/clear/size) may run under this lock; line rendering,
 * which can run regex matching and diagnostics, must happen outside it.
 */
@OptIn(ExperimentalAtomicApi::class)
internal class RenderLock {
    private val locked = AtomicBoolean(false)

    fun <T> withLock(block: () -> T): T {
        while (!locked.compareAndSet(expectedValue = false, newValue = true)) {
            // Spin: the guarded cache operations are short.
        }
        try {
            return block()
        } finally {
            locked.store(false)
        }
    }
}
