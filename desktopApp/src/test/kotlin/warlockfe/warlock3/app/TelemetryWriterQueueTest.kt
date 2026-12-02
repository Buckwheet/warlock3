package warlockfe.warlock3.app

import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class TelemetryWriterQueueTest {
    @Test
    fun `a full queue drops the OLDEST task`() {
        val queue = TelemetryWriterQueue(capacity = 10)
        val started = CountDownLatch(1)
        val release = CountDownLatch(1)
        val executed = java.util.Collections.synchronizedList(mutableListOf<Int>())
        queue.offer {
            started.countDown()
            release.await()
            executed.add(0)
        }
        assertTrue(started.await(5, TimeUnit.SECONDS))
        for (i in 1..60) queue.offer { executed.add(i) }
        release.countDown()
        assertTrue(queue.flush(5000))
        // Executed list must equal [0, 51, 52, ..., 60]
        assertEquals((listOf(0) + (51..60).toList()), executed.toList())
        for (i in 51..60) assertTrue(executed.contains(i))
        for (i in 1..50) assertTrue(!executed.contains(i))
        assertEquals(50, queue.dropped.get())
    }

    @Test
    fun `offer never blocks the producer`() {
        val queue = TelemetryWriterQueue(capacity = 10)
        val started = CountDownLatch(1)
        val release = CountDownLatch(1)
        queue.offer {
            started.countDown()
            release.await()
        }
        assertTrue(started.await(5, TimeUnit.SECONDS))
        val start = System.currentTimeMillis()
        for (i in 0 until 1000) queue.offer { }
        val elapsed = System.currentTimeMillis() - start
        release.countDown()
        queue.flush(5000)
        assertTrue(elapsed < 1000, "offer loop took $elapsed ms")
    }

    @Test
    fun `a throwing task is counted and the worker survives`() {
        val queue = TelemetryWriterQueue(capacity = 10)
        val ran = CountDownLatch(1)
        queue.offer { throw RuntimeException("boom") }
        queue.offer { throw RuntimeException("boom") }
        queue.offer { ran.countDown() }
        assertTrue(queue.flush(5000))
        assertEquals(2, queue.errors.get())
        assertTrue(ran.await(5, TimeUnit.SECONDS))
    }

    @Test
    fun `takeOverheadNanos reports writer time once`() {
        val queue = TelemetryWriterQueue(capacity = 10)
        queue.offer { Thread.sleep(5) }
        assertTrue(queue.flush(5000))
        assertTrue(queue.takeOverheadNanos() >= 5_000_000)
        assertEquals(0, queue.takeOverheadNanos())
    }

    @Test
    fun `a task offered to an idle writer runs`() {
        val queue = TelemetryWriterQueue(capacity = 10)
        Thread.sleep(100)
        val ran = CountDownLatch(1)
        queue.offer { ran.countDown() }
        assertTrue(ran.await(5, TimeUnit.SECONDS))
    }

    @Test
    fun `the writer thread parks while the queue is empty`() {
        val before =
            Thread
                .getAllStackTraces()
                .keys
                .filter { it.name == "telemetry-writer" }
                .toSet()
        val queue = TelemetryWriterQueue(capacity = 10)
        Thread.sleep(200)
        val writer = Thread.getAllStackTraces().keys.single { it.name == "telemetry-writer" && it !in before }
        assertTrue(writer.state == Thread.State.WAITING || writer.state == Thread.State.TIMED_WAITING)
        assertEquals(0, queue.dropped.get())
    }

    @Test
    fun `each offer past capacity drops one queued task and counts it`() {
        val queue = TelemetryWriterQueue(capacity = 2)
        val started = CountDownLatch(1)
        val release = CountDownLatch(1)
        val executed = java.util.Collections.synchronizedList(mutableListOf<Int>())
        queue.offer {
            started.countDown()
            release.await()
            executed.add(0)
        }
        assertTrue(started.await(5, TimeUnit.SECONDS))
        for (i in 1..5) queue.offer { executed.add(i) }
        release.countDown()
        assertTrue(queue.flush(5000))
        assertEquals(listOf(0, 4, 5), executed.toList())
        assertEquals(3, queue.dropped.get())
    }

    @Test
    fun `flush wakes promptly once the writer drains`() {
        val queue = TelemetryWriterQueue(capacity = 10)
        queue.offer { Thread.sleep(50) }
        val start = System.currentTimeMillis()
        assertTrue(queue.flush(5000))
        assertTrue(System.currentTimeMillis() - start < 4000, "flush took too long; idle signal missing?")
    }
}
