package warlockfe.warlock3.compose.ui.window

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import java.util.Collections
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class StreamProfilingTest {
    @BeforeTest
    fun enableProfiling() {
        StreamProfiling.enabled = true
    }

    @AfterTest
    fun restoreProfiling() {
        StreamProfiling.enabled = false
        StreamProfiling.onReport = null
        StreamProfiling.onStall = null
    }

    @Test
    fun `stall and window report reach the callbacks while enabled`() =
        runBlocking {
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            val queue = StreamWorkQueue(scope)
            val stalls = Collections.synchronizedList(mutableListOf<StreamStallEvent>())
            val reports = Collections.synchronizedList(mutableListOf<StreamProfileSnapshot>())
            val firstReport = CompletableDeferred<StreamProfileSnapshot>()
            StreamProfiling.onStall = { stalls += it }
            StreamProfiling.onReport = {
                reports += it
                firstReport.complete(it)
            }
            val started = CompletableDeferred<Unit>()
            val gate = CompletableDeferred<Unit>()
            try {
                queue.submit("blocker") {
                    started.complete(Unit)
                    gate.await()
                }
                started.await()
                // Sits in the channel behind the blocker for longer than stallThreshold, so it is a stall.
                queue.submit("queued") {}
                delay(60)
                gate.complete(Unit)
                queue.awaitFlushed()

                val stall = stalls.firstOrNull { it.label == "queued" }
                assertNotNull(stall)
                assertTrue(
                    stall.waitedMs >= StreamProfiling.stallThreshold.inWholeMilliseconds,
                    "waited ${stall.waitedMs}ms should reach the 15ms threshold",
                )
                assertTrue(stall.queueDepth >= 0)
                assertTrue(stall.timestamp.isNotBlank())

                // Cross one report window; the next op emits the window the queue accumulated.
                delay(StreamProfiling.reportInterval.inWholeMilliseconds + 100)
                queue.submit("after-window") {}
                val snapshot = withTimeout(5_000) { firstReport.await() }
                assertEquals(queue.tag, snapshot.tag)
                assertTrue(snapshot.ops >= 4, "expected the whole window, saw ${snapshot.ops} ops")
                assertTrue(
                    snapshot.windowMs >= StreamProfiling.reportInterval.inWholeMilliseconds,
                    "window was only ${snapshot.windowMs}ms",
                )
                assertTrue(snapshot.topOps.contains("after-window"))
            } finally {
                scope.cancel()
            }
        }

    @Test
    fun `disabled profiling invokes neither callback`() =
        runBlocking {
            StreamProfiling.enabled = false
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            val queue = StreamWorkQueue(scope)
            val stallCalls = AtomicInteger()
            val reportCalls = AtomicInteger()
            StreamProfiling.onStall = { stallCalls.incrementAndGet() }
            StreamProfiling.onReport = { reportCalls.incrementAndGet() }
            val started = CompletableDeferred<Unit>()
            val gate = CompletableDeferred<Unit>()
            try {
                queue.submit("blocker") {
                    started.complete(Unit)
                    gate.await()
                }
                started.await()
                queue.submit("queued") {}
                // Long enough to be a stall if the instrumentation were installed.
                delay(60)
                gate.complete(Unit)
                queue.awaitFlushed()
                // Past a report window as well: with profiling off nothing tracks the window.
                delay(StreamProfiling.reportInterval.inWholeMilliseconds + 100)
                queue.submit("after-window") {}
                queue.awaitFlushed()

                assertEquals(0, stallCalls.get())
                assertEquals(0, reportCalls.get())
            } finally {
                scope.cancel()
            }
        }

    @Test
    fun `disabling while ops are queued suppresses their later stalls and reports`() =
        runBlocking {
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            val queue = StreamWorkQueue(scope)
            val stallCalls = AtomicInteger()
            val reportCalls = AtomicInteger()
            StreamProfiling.onStall = { stallCalls.incrementAndGet() }
            StreamProfiling.onReport = { reportCalls.incrementAndGet() }
            val started = CompletableDeferred<Unit>()
            val gate = CompletableDeferred<Unit>()
            try {
                queue.submit("blocker") {
                    started.complete(Unit)
                    gate.await()
                }
                started.await()
                // Admitted while profiling is on, so it is wrapped; it runs only after Stop.
                queue.submit("queued") {}
                // Past both the stall threshold and the report window before profiling is stopped.
                delay(StreamProfiling.reportInterval.inWholeMilliseconds + 100)
                StreamProfiling.enabled = false
                gate.complete(Unit)
                queue.awaitFlushed()

                assertEquals(0, stallCalls.get(), "a stall was published after Stop profiling")
                assertEquals(0, reportCalls.get(), "a report was published after Stop profiling")
            } finally {
                scope.cancel()
            }
        }
}
