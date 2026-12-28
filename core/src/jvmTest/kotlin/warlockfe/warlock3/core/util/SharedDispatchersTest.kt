package warlockfe.warlock3.core.util

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.Runnable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.EmptyCoroutineContext
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource

class SharedDispatchersTest {
    @Test
    fun saturatingBlockingIoDoesNotDelayNetworkContinuations() =
        runBlocking {
            // Dispatchers.IO runs max(64, cores) blocking tasks at once; occupy every slot.
            val blockingThreads = maxOf(64, Runtime.getRuntime().availableProcessors())
            val entered = CountDownLatch(blockingThreads)
            val release = CountDownLatch(1)
            val job = SupervisorJob()
            val scope = CoroutineScope(job + SharedDispatchers.blockingIo)
            try {
                repeat(blockingThreads + 8) {
                    scope.launch {
                        entered.countDown()
                        release.await()
                    }
                }
                assertTrue(entered.await(10, TimeUnit.SECONDS), "the blocking dispatcher never saturated")

                val started = TimeSource.Monotonic.markNow()
                val result =
                    withTimeoutOrNull(3.seconds) {
                        withContext(SharedDispatchers.network) { 42 }
                    }
                val elapsed = started.elapsedNow()
                assertNotNull(result, "a network continuation was stuck behind saturated blockingIo")
                assertTrue(elapsed < 1.seconds, "network continuation waited $elapsed")
            } finally {
                release.countDown()
                withTimeoutOrNull(5.seconds) { job.cancelAndJoin() }
            }
        }

    @Test
    fun queueLatencyIsSampledOnlyWhenTrackingIsEnabled() {
        val manual = QueuedDispatcher()
        val tracked = InstrumentedDispatcher(manual) { true }
        val untracked = InstrumentedDispatcher(manual) { false }

        var ran = false
        val task = Runnable { ran = true }
        tracked.dispatch(EmptyCoroutineContext, task)
        Thread.sleep(5)
        assertEquals(0L, tracked.latency.snapshot().samples, "recorded before the task ran")
        manual.runQueued()

        assertTrue(ran)
        val snapshot = tracked.latency.snapshot()
        assertEquals(1L, snapshot.samples)
        assertTrue(snapshot.last.isPositive(), "queue delay was ${snapshot.last}")
        tracked.latency.reset()
        assertEquals(0L, tracked.latency.snapshot().samples)

        untracked.dispatch(EmptyCoroutineContext, task)
        manual.runQueued()
        assertEquals(0L, untracked.latency.snapshot().samples)
    }

    private class QueuedDispatcher : CoroutineDispatcher() {
        private val queue = ArrayDeque<Runnable>()

        override fun dispatch(
            context: CoroutineContext,
            block: Runnable,
        ) {
            synchronized(queue) { queue.addLast(block) }
        }

        fun runQueued() {
            while (true) {
                val next = synchronized(queue) { queue.removeFirstOrNull() } ?: return
                next.run()
            }
        }
    }
}
