package warlockfe.warlock3.app

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull

class FrameStallDetectorTest {

    @Test
    fun `a gap of 249 ms produces no event`() {
        var now = 0L
        val detector = FrameStallDetector { now }
        assertNull(detector.onFrame(null))
        now = 249_000_000L
        assertNull(detector.onFrame(null))
    }

    @Test
    fun `a gap of exactly 250 ms produces one event`() {
        var now = 0L
        val detector = FrameStallDetector { now }
        detector.onFrame(null)
        now = 250_000_000L
        assertNotNull(detector.onFrame(null))
    }

    @Test
    fun `the event reports the gap in milliseconds`() {
        var now = 0L
        val detector = FrameStallDetector { now }
        detector.onFrame(null)
        now = 250_000_000L
        val event = detector.onFrame(null)
        assertNotNull(event)
        assertEquals(250.0, event.gapMs, 0.001)
    }

    @Test
    fun `focus is taken from the frame that opened the gap and the frame that closed it`() {
        var now = 0L
        val detector = FrameStallDetector { now }
        detector.onFrame(true)
        now = 300_000_000L
        val event = detector.onFrame(false)
        assertNotNull(event)
        assertEquals(true, event.focusedBefore)
        assertEquals(false, event.focusedAfter)
    }

    @Test
    fun `a null focus is passed through as null`() {
        var now = 0L
        val detector = FrameStallDetector { now }
        detector.onFrame(null)
        now = 300_000_000L
        val event = detector.onFrame(null)
        assertNotNull(event)
        assertNull(event.focusedBefore)
        assertNull(event.focusedAfter)
    }

    @Test
    fun `two long gaps produce two events`() {
        var now = 0L
        val detector = FrameStallDetector { now }
        detector.onFrame(null)
        now = 300_000_000L
        val first = detector.onFrame(null)
        now = 600_000_000L
        val second = detector.onFrame(null)
        assertNotNull(first)
        assertNotNull(second)
    }

    @Test
    fun `a short gap after a long one is not an event`() {
        var now = 0L
        val detector = FrameStallDetector { now }
        detector.onFrame(null)
        now = 300_000_000L
        assertNotNull(detector.onFrame(null))
        now = 310_000_000L
        assertNull(detector.onFrame(null))
    }

    @Test
    fun `a fresh detector has no open gap`() {
        var now = 5_000_000_000L
        val detector = FrameStallDetector { now }
        assertNull(detector.onFrame(null))
    }
}
