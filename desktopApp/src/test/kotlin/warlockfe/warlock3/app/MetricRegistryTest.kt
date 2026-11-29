package warlockfe.warlock3.app

import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonPrimitive
import java.util.concurrent.atomic.AtomicLong
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertSame
import kotlin.test.assertTrue

class MetricRegistryTest {
    @Test
    fun `a gauge is read at each read, not at registration`() {
        val reg = MetricRegistry()
        var v = 1.0
        reg.gauge("g") { v }
        assertEquals(JsonPrimitive(1.0), reg.read()["g"])
        v = 2.0
        assertEquals(JsonPrimitive(2.0), reg.read()["g"])
    }

    @Test
    fun `a gauge that reads null is JSON null, never 0`() {
        val reg = MetricRegistry()
        reg.gauge("g") { null }
        assertEquals(JsonNull, reg.read()["g"])
    }

    @Test
    fun `a gauge whose reader throws reads as JSON null and the registry still reads`() {
        val reg = MetricRegistry()
        reg.gauge("bad") { throw IllegalStateException("boom") }
        reg.gauge("good") { 3.0 }
        val r = reg.read()
        assertEquals(JsonNull, r["bad"])
        assertEquals(JsonPrimitive(3.0), r["good"])
    }

    @Test
    fun `a counter is shared by name and tags and starts at 0`() {
        val reg = MetricRegistry()
        val a = reg.counter("c", mapOf("t" to "1"))
        assertEquals(0L, a.get())
        val b = reg.counter("c", mapOf("t" to "1"))
        assertSame(a, b)
        a.incrementAndGet()
        assertEquals(JsonPrimitive(1L), reg.read()["c{t=1}"])
    }

    @Test
    fun `tag order does not make a second series`() {
        assertEquals(
            seriesKey("n", mapOf("b" to "2", "a" to "1")),
            seriesKey("n", mapOf("a" to "1", "b" to "2")),
        )
    }

    @Test
    fun `series beyond the cap are dropped and counted`() {
        val reg = MetricRegistry(maxSeries = 2)
        reg.gauge("g1") { 1.0 }
        reg.gauge("g2") { 2.0 }
        reg.gauge("g3") { 3.0 }
        assertEquals(1L, reg.droppedSeries.get())
        assertFalse(reg.read().containsKey("g3"))
    }

    @Test
    fun `an overflow counter still accepts increments`() {
        val reg = MetricRegistry(maxSeries = 1)
        reg.gauge("g1") { 1.0 }
        val c = reg.counter("c")
        c.incrementAndGet()
        assertFalse(reg.read().containsKey("c"))
    }
}
