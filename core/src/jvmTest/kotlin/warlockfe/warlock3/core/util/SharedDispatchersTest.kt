package warlockfe.warlock3.core.util

import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class SharedDispatchersTest {
    @Test
    fun `io dispatcher runs no more than its declared parallelism at once`() =
        runBlocking {
            val limit = SharedDispatchers.IO_PARALLELISM
            val entered = AtomicInteger()
            val allStarted = CountDownLatch(limit)
            val release = CountDownLatch(1)
            val jobs =
                (1..limit + 8).map {
                    launch(SharedDispatchers.io) {
                        entered.incrementAndGet()
                        allStarted.countDown()
                        release.await()
                    }
                }
            try {
                assertTrue(allStarted.await(10, TimeUnit.SECONDS), "fewer than $limit tasks started")
                Thread.sleep(200) // the extra tasks must stay queued, not open more workers
                assertEquals(limit, entered.get())
            } finally {
                release.countDown()
                jobs.joinAll()
            }
        }
}
