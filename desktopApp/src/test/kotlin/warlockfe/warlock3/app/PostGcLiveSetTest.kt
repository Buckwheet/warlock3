package warlockfe.warlock3.app

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonPrimitive
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class PostGcLiveSetTest {
    private val mb = 1024.0 * 1024.0

    @Test
    fun `each collection records one post-GC point`() {
        val registry = MetricRegistry()
        val live = PostGcLiveSet(registry)
        live.onCollection((3 * mb).toLong(), 5.0)
        assertEquals(3.0, live.latestMb())
        assertEquals(1, live.historyMb().size)
    }

    @Test
    fun `only the last ten post-GC values are kept`() {
        val registry = MetricRegistry()
        val live = PostGcLiveSet(registry)
        for (i in 1..12) live.onCollection((i * mb).toLong(), 1.0)
        val history = live.historyMb()
        assertEquals(10, history.size)
        assertEquals(3.0, history[0].jsonPrimitive.content.toDouble())
    }

    @Test
    fun `each collection records its pause in gc pauseMs`() {
        val registry = MetricRegistry()
        val live = PostGcLiveSet(registry)
        live.onCollection((1 * mb).toLong(), 12.0)
        val snapshot = registry.snapshotJson()
        val count = (snapshot["gc.pauseMs"] as JsonObject)["count"]!!.jsonPrimitive.content.toInt()
        assertEquals(1, count)
    }

    @Test
    fun `no pause recorded when onCollection was not called`() {
        val registry = MetricRegistry()
        PostGcLiveSet(registry)
        val snapshot = registry.snapshotJson()
        val count = (snapshot["gc.pauseMs"] as JsonObject)["count"]!!.jsonPrimitive.content.toInt()
        assertEquals(0, count)
    }

    @Test
    fun `with no GC notification source the capability is false and the gauges read null`() {
        val registry = MetricRegistry()
        registerPostGcLiveSet(registry, attach = { false })
        assertEquals(JsonPrimitive(false), registry.capabilitiesJson()["postGcLiveSet"])
        assertEquals(JsonNull, registry.read()["heap.postGcLiveMb"])
        assertFalse(
            (
                registry.read()["heap.postGcLiveMb"] is JsonPrimitive &&
                    registry.read()["heap.postGcLiveMb"]!!.jsonPrimitive.content == "0.0"
            ),
        )
    }
}
