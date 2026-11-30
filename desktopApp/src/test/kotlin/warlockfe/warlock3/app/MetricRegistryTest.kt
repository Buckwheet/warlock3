package warlockfe.warlock3.app

import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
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

class MetricRegistryHistogramTest {
    @Test
    fun `a histogram appears in the snapshot with count and p95`() {
        val reg = MetricRegistry()
        val h = reg.histogram("lat")
        repeat(100) { h.record(it.toDouble() * 0.1) }
        val snap = reg.snapshotJson()
        val obj = snap["lat"]!!.jsonObject
        assertTrue(obj.containsKey("count"))
        assertTrue(obj.containsKey("p95"))
        assertEquals(100L, obj["count"]!!.jsonPrimitive.long)
    }

    @Test
    fun `an empty histogram appears with count 0 and no zero percentiles`() {
        val reg = MetricRegistry()
        reg.histogram("lat")
        val obj = reg.snapshotJson()["lat"]!!.jsonObject
        assertEquals(0L, obj["count"]!!.jsonPrimitive.long)
        assertFalse(obj.toString().contains("0.0"))
    }

    @Test
    fun `snapshotJson drains histograms, the second snapshot has count 0`() {
        val reg = MetricRegistry()
        val h = reg.histogram("lat")
        repeat(10) { h.record(1.0) }
        assertEquals(
            10L,
            reg
                .snapshotJson()["lat"]!!
                .jsonObject["count"]!!
                .jsonPrimitive.long,
        )
        assertEquals(
            0L,
            reg
                .snapshotJson()["lat"]!!
                .jsonObject["count"]!!
                .jsonPrimitive.long,
        )
    }

    @Test
    fun `telemetryDroppedSeries is present at 0 and counts overflow`() {
        val reg = MetricRegistry()
        assertEquals(0L, reg.snapshotJson()["telemetryDroppedSeries"]!!.jsonPrimitive.long)
        val reg2 = MetricRegistry(maxSeries = 1)
        reg2.gauge("g1") { 1.0 }
        reg2.gauge("g2") { 2.0 }
        assertEquals(1L, reg2.snapshotJson()["telemetryDroppedSeries"]!!.jsonPrimitive.long)
    }

    @Test
    fun `a histogram over the cap is dropped and counted`() {
        val reg = MetricRegistry(maxSeries = 1)
        reg.gauge("g1") { 1.0 }
        val h = reg.histogram("lat")
        h.record(1.0)
        val snap = reg.snapshotJson()
        assertFalse(snap.containsKey("lat"))
        assertEquals(1L, snap["telemetryDroppedSeries"]!!.jsonPrimitive.long)
    }
}
