package warlockfe.warlock3.app

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class FrameStallDetectorTest {
    @Test
    fun `a gap of 249 ms produces no event`() {
        var now = 0L
        val detector = FrameStallDetector { now }
        assertNull(detector.onFrame(Thread.currentThread(), null))
        now = 249_000_000L
        assertNull(detector.onFrame(Thread.currentThread(), null))
    }

    @Test
    fun `a gap of exactly 250 ms produces one event`() {
        var now = 0L
        val detector = FrameStallDetector { now }
        detector.onFrame(Thread.currentThread(), null)
        now = 250_000_000L
        assertNotNull(detector.onFrame(Thread.currentThread(), null))
    }

    @Test
    fun `the event reports the gap in milliseconds`() {
        var now = 0L
        val detector = FrameStallDetector { now }
        detector.onFrame(Thread.currentThread(), null)
        now = 250_000_000L
        val event = detector.onFrame(Thread.currentThread(), null)
        assertNotNull(event)
        assertEquals(250.0, event.gapMs, 0.001)
    }

    @Test
    fun `focus is taken from the frame that opened the gap and the frame that closed it`() {
        var now = 0L
        val detector = FrameStallDetector { now }
        detector.onFrame(Thread.currentThread(), true)
        now = 300_000_000L
        val event = detector.onFrame(Thread.currentThread(), false)
        assertNotNull(event)
        assertEquals(true, event.focusedBefore)
        assertEquals(false, event.focusedAfter)
    }

    @Test
    fun `a null focus is passed through as null`() {
        var now = 0L
        val detector = FrameStallDetector { now }
        detector.onFrame(Thread.currentThread(), null)
        now = 300_000_000L
        val event = detector.onFrame(Thread.currentThread(), null)
        assertNotNull(event)
        assertNull(event.focusedBefore)
        assertNull(event.focusedAfter)
    }

    @Test
    fun `two long gaps produce two events`() {
        var now = 0L
        val detector = FrameStallDetector { now }
        detector.onFrame(Thread.currentThread(), null)
        now = 300_000_000L
        val first = detector.onFrame(Thread.currentThread(), null)
        now = 600_000_000L
        val second = detector.onFrame(Thread.currentThread(), null)
        assertNotNull(first)
        assertNotNull(second)
    }

    @Test
    fun `a short gap after a long one is not an event`() {
        var now = 0L
        val detector = FrameStallDetector { now }
        detector.onFrame(Thread.currentThread(), null)
        now = 300_000_000L
        assertNotNull(detector.onFrame(Thread.currentThread(), null))
        now = 310_000_000L
        assertNull(detector.onFrame(Thread.currentThread(), null))
    }

    @Test
    fun `a fresh detector has no open gap`() {
        var now = 5_000_000_000L
        val detector = FrameStallDetector { now }
        assertNull(detector.onFrame(Thread.currentThread(), null))
    }

    @Test
    fun `poll below the stall threshold captures nothing`() {
        var now = 0L
        val detector = FrameStallDetector { now }
        detector.onFrame(Thread.currentThread(), null)
        now = 249_000_000L
        detector.poll()
        now = 300_000_000L
        val event = detector.onFrame(Thread.currentThread(), null)
        assertNotNull(event)
        assertEquals(emptyList(), event.stack)
        assertNull(event.stackAtMs)
    }

    @Test
    fun `poll at the threshold captures the UI thread stack`() {
        var now = 0L
        val detector = FrameStallDetector { now }
        detector.onFrame(Thread.currentThread(), null)
        now = 250_000_000L
        detector.poll()
        now = 300_000_000L
        val event = detector.onFrame(Thread.currentThread(), null)
        assertNotNull(event)
        assertTrue(event.stack.isNotEmpty())
        assertEquals(250.0, event.stackAtMs!!, 0.001)
    }

    @Test
    fun `the stack is bounded at 25 frames`() {
        var now = 0L
        val detector = FrameStallDetector { now }
        detector.onFrame(Thread.currentThread(), null)
        now = 250_000_000L
        detector.poll()
        now = 300_000_000L
        val event = detector.onFrame(Thread.currentThread(), null)
        assertNotNull(event)
        assertTrue(event.stack.size in 1..25)
    }

    @Test
    fun `polling many times in one gap captures once and keeps the first time`() {
        var now = 0L
        val detector = FrameStallDetector { now }
        detector.onFrame(Thread.currentThread(), null)
        now = 250_000_000L
        detector.poll()
        now = 400_000_000L
        repeat(10) { detector.poll() }
        now = 500_000_000L
        val event = detector.onFrame(Thread.currentThread(), null)
        assertNotNull(event)
        assertEquals(250.0, event.stackAtMs!!, 0.001)
    }

    @Test
    fun `a gap that ends before any poll has an empty stack and null stackAtMs`() {
        var now = 0L
        val detector = FrameStallDetector { now }
        detector.onFrame(Thread.currentThread(), null)
        now = 300_000_000L
        val event = detector.onFrame(Thread.currentThread(), null)
        assertNotNull(event)
        assertEquals(emptyList(), event.stack)
        assertNull(event.stackAtMs)
    }

    @Test
    fun `a capture does not carry into the next gap`() {
        var now = 0L
        val detector = FrameStallDetector { now }
        detector.onFrame(Thread.currentThread(), null)
        now = 250_000_000L
        detector.poll()
        now = 300_000_000L
        val first = detector.onFrame(Thread.currentThread(), null)
        assertNotNull(first)
        assertTrue(first.stack.isNotEmpty())
        now = 600_000_000L
        val second = detector.onFrame(Thread.currentThread(), null)
        assertNotNull(second)
        assertEquals(emptyList(), second.stack)
        assertNull(second.stackAtMs)
    }

    @Test
    fun `poll at the threshold captures the main thread stack too`() {
        var now = 0L
        val detector = FrameStallDetector(mainThread = { FakeThread("main", 3) }) { now }
        detector.onFrame(Thread.currentThread(), null)
        now = 250_000_000L
        detector.poll()
        now = 300_000_000L
        val event = detector.onFrame(Thread.currentThread(), null)
        assertNotNull(event)
        assertEquals(listOf("fake.Main.frame0", "fake.Main.frame1", "fake.Main.frame2"), event.mainStack)
        assertTrue(event.stack.isNotEmpty())
    }

    @Test
    fun `no main stack is taken before the threshold`() {
        var now = 0L
        var calls = 0
        val detector =
            FrameStallDetector(mainThread = {
                calls++
                FakeThread("main", 3)
            }) { now }
        detector.onFrame(Thread.currentThread(), null)
        now = 249_000_000L
        detector.poll()
        assertEquals(0, calls)
        now = 300_000_000L
        val event = detector.onFrame(Thread.currentThread(), null)
        assertNotNull(event)
        assertEquals(emptyList(), event.mainStack)
    }

    @Test
    fun `polling many times in one gap calls the main provider once`() {
        var now = 0L
        var calls = 0
        val detector =
            FrameStallDetector(mainThread = {
                calls++
                FakeThread("main", 3)
            }) { now }
        detector.onFrame(Thread.currentThread(), null)
        now = 250_000_000L
        repeat(10) { detector.poll() }
        assertEquals(1, calls)
    }

    @Test
    fun `the main stack is capped at 25 frames`() {
        var now = 0L
        val detector = FrameStallDetector(mainThread = { FakeThread("main", 40) }) { now }
        detector.onFrame(Thread.currentThread(), null)
        now = 250_000_000L
        detector.poll()
        now = 300_000_000L
        val event = detector.onFrame(Thread.currentThread(), null)
        assertNotNull(event)
        assertEquals(25, event.mainStack.size)
    }

    @Test
    fun `a missing main thread leaves mainStack empty and the event otherwise normal`() {
        var now = 0L
        val detector = FrameStallDetector(mainThread = { null }) { now }
        detector.onFrame(Thread.currentThread(), true)
        now = 250_000_000L
        detector.poll()
        now = 300_000_000L
        val event = detector.onFrame(Thread.currentThread(), false)
        assertNotNull(event)
        assertEquals(emptyList(), event.mainStack)
        assertTrue(event.stack.isNotEmpty())
        assertEquals(250.0, event.stackAtMs!!, 0.001)
        assertEquals(300.0, event.gapMs, 0.001)
        assertEquals(true, event.focusedBefore)
    }

    @Test
    fun `a gap that ends before any poll has an empty mainStack`() {
        var now = 0L
        val detector = FrameStallDetector(mainThread = { FakeThread("main", 3) }) { now }
        detector.onFrame(Thread.currentThread(), null)
        now = 300_000_000L
        val event = detector.onFrame(Thread.currentThread(), null)
        assertNotNull(event)
        assertEquals(emptyList(), event.mainStack)
        assertNull(event.stackAtMs)
    }

    @Test
    fun `both captured stacks carry their thread names`() {
        var now = 0L
        val detector = FrameStallDetector(mainThread = { FakeThread("main", 3) }) { now }
        detector.onFrame(Thread.currentThread(), null)
        now = 250_000_000L
        detector.poll()
        now = 300_000_000L
        val event = detector.onFrame(Thread.currentThread(), null)
        assertNotNull(event)
        assertEquals(Thread.currentThread().name, event.stackThreadName)
        assertEquals("main", event.mainStackThreadName)
    }

    @Test
    fun `thread names stay null when the gap ends before a capture`() {
        var now = 0L
        val detector = FrameStallDetector { now }
        detector.onFrame(Thread.currentThread(), null)
        now = 300_000_000L
        val event = detector.onFrame(Thread.currentThread(), null)
        assertNotNull(event)
        assertNull(event.stackThreadName)
        assertNull(event.mainStackThreadName)
    }

    @Test
    fun `mainStackThreadName is null when the main thread is missing`() {
        var now = 0L
        val detector = FrameStallDetector(mainThread = { null }) { now }
        detector.onFrame(Thread.currentThread(), null)
        now = 250_000_000L
        detector.poll()
        now = 300_000_000L
        val event = detector.onFrame(Thread.currentThread(), null)
        assertNotNull(event)
        assertEquals(Thread.currentThread().name, event.stackThreadName)
        assertNull(event.mainStackThreadName)
    }

    @Test
    fun `a later stall with no capture carries an empty mainStack`() {
        var now = 0L
        val detector = FrameStallDetector(mainThread = { FakeThread("main", 3) }) { now }
        detector.onFrame(Thread.currentThread(), null)
        now = 250_000_000L
        detector.poll()
        now = 300_000_000L
        val first = detector.onFrame(Thread.currentThread(), null)
        assertNotNull(first)
        assertTrue(first.mainStack.isNotEmpty())
        now = 600_000_000L
        val second = detector.onFrame(Thread.currentThread(), null)
        assertNotNull(second)
        assertEquals(emptyList(), second.mainStack)
    }

    @Test
    fun `a later stall with no capture carries a null stackThreadName`() {
        var now = 0L
        val detector = FrameStallDetector(mainThread = { FakeThread("main", 3) }) { now }
        detector.onFrame(Thread.currentThread(), null)
        now = 250_000_000L
        detector.poll()
        now = 300_000_000L
        val first = detector.onFrame(Thread.currentThread(), null)
        assertNotNull(first)
        assertEquals(Thread.currentThread().name, first.stackThreadName)
        now = 600_000_000L
        val second = detector.onFrame(Thread.currentThread(), null)
        assertNotNull(second)
        assertNull(second.stackThreadName)
    }

    @Test
    fun `a later stall with no capture carries a null mainStackThreadName`() {
        var now = 0L
        val detector = FrameStallDetector(mainThread = { FakeThread("main", 3) }) { now }
        detector.onFrame(Thread.currentThread(), null)
        now = 250_000_000L
        detector.poll()
        now = 300_000_000L
        val first = detector.onFrame(Thread.currentThread(), null)
        assertNotNull(first)
        assertEquals("main", first.mainStackThreadName)
        now = 600_000_000L
        val second = detector.onFrame(Thread.currentThread(), null)
        assertNotNull(second)
        assertNull(second.mainStackThreadName)
    }

    @Test
    fun `a 250 ms gap still emits and is not idle`() {
        var now = 0L
        var idle = 0
        val detector = FrameStallDetector(onIdleGap = { idle++ }) { now }
        detector.onFrame(Thread.currentThread(), null)
        now = 250_000_000L
        val event = detector.onFrame(Thread.currentThread(), null)
        assertNotNull(event)
        assertEquals(0, idle)
    }

    @Test
    fun `a three-minute gap emits nothing and calls onIdleGap once`() {
        var now = 0L
        var idle = 0
        val detector = FrameStallDetector(onIdleGap = { idle++ }) { now }
        detector.onFrame(Thread.currentThread(), null)
        now = 180_000_000_000L
        val event = detector.onFrame(Thread.currentThread(), null)
        assertNull(event)
        assertEquals(1, idle)
    }

    @Test
    fun `a gap of exactly 30 s is a stall, not idle`() {
        var now = 0L
        var idle = 0
        val detector = FrameStallDetector(onIdleGap = { idle++ }) { now }
        detector.onFrame(Thread.currentThread(), null)
        now = 30_000_000_000L
        val event = detector.onFrame(Thread.currentThread(), null)
        assertNotNull(event)
        assertEquals(0, idle)
    }

    @Test
    fun `a gap of 30 s plus 1 ns is idle`() {
        var now = 0L
        var idle = 0
        val detector = FrameStallDetector(onIdleGap = { idle++ }) { now }
        detector.onFrame(Thread.currentThread(), null)
        now = 30_000_000_001L
        val event = detector.onFrame(Thread.currentThread(), null)
        assertNull(event)
        assertEquals(1, idle)
    }

    @Test
    fun `a short gap never calls onIdleGap`() {
        var now = 0L
        var idle = 0
        val detector = FrameStallDetector(onIdleGap = { idle++ }) { now }
        detector.onFrame(Thread.currentThread(), null)
        now = 249_000_000L
        val event = detector.onFrame(Thread.currentThread(), null)
        assertNull(event)
        assertEquals(0, idle)
    }

    @Test
    fun `an idle gap does not carry into the next gap`() {
        var now = 0L
        var idle = 0
        val detector = FrameStallDetector(onIdleGap = { idle++ }) { now }
        detector.onFrame(Thread.currentThread(), null)
        now = 180_000_000_000L
        assertNull(detector.onFrame(Thread.currentThread(), null))
        now = 180_300_000_000L
        val event = detector.onFrame(Thread.currentThread(), null)
        assertNotNull(event)
        assertEquals(300.0, event.gapMs, 0.001)
        assertEquals(1, idle)
    }

    @Test
    fun `a 260 ms gap with the native loop on top is idle`() {
        var now = 0L
        var idle = 0
        val detector = FrameStallDetector(mainThread = { IdleLoopThread() }, onIdleGap = { idle++ }) { now }
        detector.onFrame(Thread.currentThread(), null)
        now = 250_000_000L
        detector.poll()
        now = 260_000_000L
        val event = detector.onFrame(Thread.currentThread(), null)
        assertNull(event)
        assertEquals(1, idle)
    }

    @Test
    fun `a 260 ms gap with the native loop only deeper in the stack is a stall`() {
        var now = 0L
        var idle = 0
        val detector = FrameStallDetector(mainThread = { DeepLoopThread() }, onIdleGap = { idle++ }) { now }
        detector.onFrame(Thread.currentThread(), null)
        now = 250_000_000L
        detector.poll()
        now = 260_000_000L
        val event = detector.onFrame(Thread.currentThread(), null)
        assertNotNull(event)
        assertEquals(0, idle)
    }

    @Test
    fun `a 260 ms gap with a non-idle main stack is a stall`() {
        var now = 0L
        var idle = 0
        val detector = FrameStallDetector(mainThread = { FakeThread("main", 3) }, onIdleGap = { idle++ }) { now }
        detector.onFrame(Thread.currentThread(), null)
        now = 250_000_000L
        detector.poll()
        now = 260_000_000L
        val event = detector.onFrame(Thread.currentThread(), null)
        assertNotNull(event)
        assertEquals(0, idle)
    }

    @Test
    fun `a native loop top frame under 250 ms is not counted here`() {
        var now = 0L
        var idle = 0
        val detector = FrameStallDetector(mainThread = { IdleLoopThread() }, onIdleGap = { idle++ }) { now }
        detector.onFrame(Thread.currentThread(), null)
        now = 250_000_000L
        detector.poll()
        now = 249_000_000L
        val event = detector.onFrame(Thread.currentThread(), null)
        assertNull(event)
        assertEquals(0, idle)
    }

    @Test
    fun `a native loop top frame at exactly 250 ms is idle`() {
        var now = 0L
        var idle = 0
        val detector = FrameStallDetector(mainThread = { IdleLoopThread() }, onIdleGap = { idle++ }) { now }
        detector.onFrame(Thread.currentThread(), null)
        now = 250_000_000L
        detector.poll()
        val event = detector.onFrame(Thread.currentThread(), null)
        assertNull(event)
        assertEquals(1, idle)
    }

    @Test
    fun `no stack is walked at 249 ms and both are walked at 250 ms`() {
        var now = 0L
        var mainCalls = 0
        val detector =
            FrameStallDetector(mainThread = {
                mainCalls++
                FakeThread("main", 3)
            }) { now }
        detector.onFrame(Thread.currentThread(), null)
        now = 249_000_000L
        detector.poll()
        assertEquals(0, mainCalls)
        now = 250_000_000L
        detector.poll()
        assertEquals(1, mainCalls)
        now = 260_000_000L
        val event = detector.onFrame(Thread.currentThread(), null)
        assertNotNull(event)
        assertEquals(260.0, event.gapMs, 0.001)
        assertEquals(250.0, event.stackAtMs!!, 0.001)
        assertTrue(event.stack.isNotEmpty())
        assertEquals(3, event.mainStack.size)
    }

    @Test
    fun `a poll at 149 ms captures nothing`() {
        var now = 0L
        val detector = FrameStallDetector { now }
        detector.onFrame(Thread.currentThread(), null)
        now = 149_000_000L
        detector.poll()
        now = 300_000_000L
        val event = detector.onFrame(Thread.currentThread(), null)
        assertNotNull(event)
        assertEquals(emptyList(), event.stack)
        assertNull(event.stackAtMs)
    }

    @Test
    fun `each gap is classified from its own capture`() {
        var now = 0L
        var idle = 0
        var calls = 0
        val detector =
            FrameStallDetector(
                mainThread = {
                    calls++
                    IdleLoopThread()
                },
                onIdleGap = { idle++ },
            ) { now }
        detector.onFrame(Thread.currentThread(), null)
        now = 250_000_000L
        detector.poll()
        now = 260_000_000L
        assertNull(detector.onFrame(Thread.currentThread(), null))
        assertEquals(1, idle)
        // A later gap inside the cooldown has no capture of its own, so it is reported as a stall.
        now = 510_000_000L
        detector.poll()
        now = 600_000_000L
        val event = detector.onFrame(Thread.currentThread(), null)
        assertNotNull(event)
        assertEquals(340.0, event.gapMs, 0.001)
        assertEquals(emptyList(), event.mainStack)
        assertEquals(1, idle)
        assertEquals(1, calls)
        // An idle gap whose own capture happened before the cooldown still ends as idle after it.
        val slow = FrameStallDetector(mainThread = { IdleLoopThread() }, onIdleGap = { idle++ }) { now }
        slow.onFrame(Thread.currentThread(), null)
        now += 250_000_000L
        slow.poll()
        now += AlertThresholds.FRAME_STALL_CAPTURE_COOLDOWN_MS * 1_000_000L
        assertNull(slow.onFrame(Thread.currentThread(), null))
        assertEquals(2, idle)
    }

    @Test
    fun `a 100 ms gap captures nothing and reports nothing`() {
        var now = 0L
        var calls = 0
        val detector =
            FrameStallDetector(mainThread = {
                calls++
                FakeThread("main", 3)
            }) { now }
        detector.onFrame(Thread.currentThread(), null)
        now = 100_000_000L
        detector.poll()
        val event = detector.onFrame(Thread.currentThread(), null)
        assertNull(event)
        assertEquals(0, calls)
    }

    @Test
    fun `a 260 ms gap polled only at 250 ms gets the stack at 250 ms`() {
        var now = 0L
        val detector = FrameStallDetector { now }
        detector.onFrame(Thread.currentThread(), null)
        now = 250_000_000L
        detector.poll()
        now = 260_000_000L
        val event = detector.onFrame(Thread.currentThread(), null)
        assertNotNull(event)
        assertEquals(250.0, event.stackAtMs!!, 0.001)
    }

    @Test
    fun `a stall inside the capture cooldown skips the stack walk but still emits`() {
        var now = 0L
        var calls = 0
        val detector =
            FrameStallDetector(mainThread = {
                calls++
                FakeThread("main", 3)
            }) { now }
        detector.onFrame(Thread.currentThread(), true)
        now = 250_000_000L
        detector.poll()
        now = 300_000_000L
        val first = detector.onFrame(Thread.currentThread(), false)
        assertNotNull(first)
        assertEquals(1, calls)
        now = 400_000_000L
        assertNull(detector.onFrame(Thread.currentThread(), false))
        // This new gap reaches the stall threshold at 650 ms, well inside the 5 s cooldown.
        now = 650_000_000L
        detector.poll()
        now = 700_000_000L
        val second = detector.onFrame(Thread.currentThread(), false)
        assertNotNull(second)
        assertEquals(300.0, second.gapMs, 0.001)
        assertEquals(emptyList(), second.stack)
        assertNull(second.stackAtMs)
        assertEquals(emptyList(), second.mainStack)
        assertNull(second.stackThreadName)
        assertEquals(1, calls)
    }

    @Test
    fun `a poll one millisecond before the cooldown ends captures nothing`() {
        var now = 0L
        var calls = 0
        val detector =
            FrameStallDetector(mainThread = {
                calls++
                FakeThread("main", 3)
            }) { now }
        detector.onFrame(Thread.currentThread(), null)
        now = 250_000_000L
        detector.poll()
        now = 300_000_000L
        assertNotNull(detector.onFrame(Thread.currentThread(), null))
        now = 400_000_000L
        assertNull(detector.onFrame(Thread.currentThread(), null))
        now = AlertThresholds.FRAME_STALL_CAPTURE_COOLDOWN_MS * 1_000_000L + 249_000_000L
        detector.poll()
        now += 11_000_000L
        val event = detector.onFrame(Thread.currentThread(), null)
        assertNotNull(event)
        assertEquals(emptyList(), event.stack)
        assertNull(event.stackAtMs)
        assertEquals(1, calls)
    }

    @Test
    fun `a poll after the capture cooldown captures a new stack`() {
        var now = 0L
        var calls = 0
        val detector =
            FrameStallDetector(mainThread = {
                calls++
                FakeThread("main", 3)
            }) { now }
        detector.onFrame(Thread.currentThread(), null)
        now = 250_000_000L
        detector.poll()
        now = 300_000_000L
        assertNotNull(detector.onFrame(Thread.currentThread(), null))
        now = 400_000_000L
        assertNull(detector.onFrame(Thread.currentThread(), null))
        // Polls inside the cooldown leave the gap uncaptured, so a later poll in the same gap captures.
        now = 550_000_000L
        detector.poll()
        now = AlertThresholds.FRAME_STALL_CAPTURE_COOLDOWN_MS * 1_000_000L + 250_000_000L
        detector.poll()
        now += 50_000_000L
        val event = detector.onFrame(Thread.currentThread(), null)
        assertNotNull(event)
        assertEquals(4850.0, event.stackAtMs!!, 0.001)
        assertTrue(event.stack.isNotEmpty())
        assertTrue(event.mainStack.isNotEmpty())
        assertEquals(2, calls)
    }

    @Test
    fun `a replacement detector built from the monitor honors the previous capture cooldown`() {
        var now = 0L
        var calls = 0
        val monitor = PerformanceMonitor()
        try {
            monitor.setEnabled(true)
            val runId = monitor.state.value.runId
            val main = {
                calls++
                FakeThread("main", 3)
            }

            fun emit(detector: FrameStallDetector): FrameStallEvent? =
                detector.onFrame(Thread.currentThread(), null)?.also { monitor.recordFrameStall(it, runId) }
            val first = frameStallDetector(monitor, runId, main) { now }
            first.onFrame(Thread.currentThread(), null)
            now = 250_000_000L
            first.poll()
            now = 300_000_000L
            assertNotNull(emit(first))
            assertEquals(1, calls)
            val replacement = frameStallDetector(monitor, runId, main) { now }
            replacement.onFrame(Thread.currentThread(), null)
            now = 550_000_000L
            replacement.poll()
            now = 650_000_000L
            val event = emit(replacement)
            assertNotNull(event)
            assertEquals(350.0, event.gapMs, 0.001)
            assertEquals(emptyList(), event.stack)
            assertNull(event.stackAtMs)
            assertEquals(1, calls)
            val gaps =
                monitor.state.value.frameStalls
                    .map { it.gapMs }
            assertEquals(listOf(300.0, 350.0), gaps)
            // Once the shared cooldown expires, the replacement captures again.
            now = AlertThresholds.FRAME_STALL_CAPTURE_COOLDOWN_MS * 1_000_000L + 250_000_000L
            replacement.poll()
            assertEquals(2, calls)
        } finally {
            monitor.setEnabled(false)
        }
    }

    private class IdleLoopThread : Thread("main") {
        override fun getStackTrace(): Array<StackTraceElement> =
            arrayOf(
                StackTraceElement("org.example.NativeTaoBridge", "nativeRunBlocking", null, -1),
                StackTraceElement("fake.Main", "run", null, -1),
            )
    }

    private class DeepLoopThread : Thread("main") {
        override fun getStackTrace(): Array<StackTraceElement> =
            arrayOf(
                StackTraceElement("fake.Main", "frame0", null, -1),
                StackTraceElement("org.example.NativeTaoBridge", "nativeRunBlocking", null, -1),
            )
    }

    private class FakeThread(
        name: String,
        private val frameCount: Int,
    ) : Thread(name) {
        override fun getStackTrace(): Array<StackTraceElement> = Array(frameCount) { StackTraceElement("fake.Main", "frame$it", null, -1) }
    }
}
