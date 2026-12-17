package warlockfe.warlock3.compose.ui.window

import kotlin.concurrent.atomics.AtomicBoolean
import kotlin.concurrent.atomics.ExperimentalAtomicApi

/**
 * A minimal mutual-exclusion lock usable from common code. Used to guard the stream's
 * [LineRenderCache], whose `LinkedHashMap` mutates on reads (LRU promotion) while the UI thread
 * reads rendered lines and the stream work queue clears the cache.
 *
 * Critically short critical sections are expected; contention only happens when a styling change
 * clears the cache while a line is being rendered.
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
