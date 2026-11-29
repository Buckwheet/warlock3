package warlockfe.warlock3.app

import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class UiLagProbeTest {
    @Test
    fun `a probe that runs 25 ms after it started records 25 ms`() {
        var now = 1_000_000_000L
        val reg = MetricRegistry()
        val probe = UiLagProbe(reg) { now }
        val start = probe.started()
        now += 25_000_000L
        probe.ranOnUi(start)
        val snap = reg.snapshotJson()
        assertEquals(25.0, snap["uiLagMs"]!!.jsonPrimitive.content.toDouble())
        assertEquals(1, snap["uiLagHistMs"]!!.jsonObject["count"]!!.jsonPrimitive.long)
    }

    @Test
    fun `no probe run reads uiLagMs as JSON null, never 0`() {
        val reg = MetricRegistry()
        UiLagProbe(reg) { 0L }
        val snap = reg.snapshotJson()
        assertEquals(kotlinx.serialization.json.JsonNull, snap["uiLagMs"])
        assertTrue(!snap.toString().contains("0.0"))
    }

    @Test
    fun `the uiLag capability is true`() {
        val reg = MetricRegistry()
        UiLagProbe(reg) { 0L }
        assertEquals(
            true,
            reg
                .capabilitiesJson()["uiLag"]!!
                .jsonPrimitive.content
                .toBoolean(),
        )
    }
}
