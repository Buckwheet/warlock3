package warlockfe.warlock3.core.util

import kotlinx.coroutines.Runnable
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
import kotlin.coroutines.EmptyCoroutineContext
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class SharedDispatchersTest {
    @Test
    fun queueLatencyIsSampledOnlyWhenTrackingIsEnabled() =
        runTest {
            val tracked = InstrumentedDispatcher(StandardTestDispatcher(testScheduler)) { true }
            val untracked = InstrumentedDispatcher(StandardTestDispatcher(testScheduler)) { false }
            tracked.dispatch(EmptyCoroutineContext, Runnable {})
            Thread.sleep(5)
            assertEquals(0L, tracked.snapshot().samples, "recorded before the task ran")
            testScheduler.advanceUntilIdle()
            assertEquals(1L, tracked.snapshot().samples)
            assertTrue(tracked.snapshot().max.isPositive(), "queue delay was ${tracked.snapshot().max}")
            untracked.dispatch(EmptyCoroutineContext, Runnable {})
            testScheduler.advanceUntilIdle()
            assertEquals(0L, untracked.snapshot().samples)
        }
}
