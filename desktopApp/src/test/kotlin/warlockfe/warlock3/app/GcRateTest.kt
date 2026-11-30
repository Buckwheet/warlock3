package warlockfe.warlock3.app

import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse

class GcRateTest {
    private var clock = 0L
    private var gc = GcTotals(0, 0)
    private var alloc = 0L

    private fun rate(allocReader: () -> Long? = { alloc }): GcRate =
        GcRate(
            now = { clock },
            gcTotals = { gc },
            allocatedBytes = allocReader,
        )

    @Test
    fun `the first read has no baseline and reads JSON null`() {
        val r = rate()
        val out = r.read().jsonObject
        assertEquals(JsonNull, out["percentOfInterval"])
        assertEquals(JsonNull, out["allocMbPerSec"])
        assertFalse(out["percentOfInterval"]!!.jsonPrimitive.content == "0.0")
    }

    @Test
    fun `GC percent is GC time over wall time since the last read`() {
        val r = rate()
        r.read()
        clock = 5_000_000_000L
        gc = GcTotals(10, 500)
        val out = r.read().jsonObject
        assertEquals(10.0, out["percentOfInterval"]!!.jsonPrimitive.content.toDouble())
    }

    @Test
    fun `allocation rate is bytes over wall time since the last read`() {
        val r = rate()
        r.read()
        clock = 5_000_000_000L
        alloc = 50L * 1024 * 1024
        val out = r.read().jsonObject
        assertEquals(10.0, out["allocMbPerSec"]!!.jsonPrimitive.content.toDouble())
    }

    @Test
    fun `a decrease in allocated bytes never gives a negative rate`() {
        val r = rate()
        alloc = 50L * 1024 * 1024
        r.read()
        clock = 5_000_000_000L
        alloc = 10L * 1024 * 1024
        val out = r.read().jsonObject
        val v = out["allocMbPerSec"]!!.jsonPrimitive.content.toDouble()
        assertFalse(v < 0)
    }
}
