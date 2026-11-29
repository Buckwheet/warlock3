package warlockfe.warlock3.app

import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.jsonPrimitive
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class OffHeapMemoryTest {
    private val mb = 1024.0 * 1024.0

    @Test
    fun `the gap is process committed minus heap and non-heap committed`() {
        val registry = MetricRegistry()
        registerOffHeap(
            registry,
            processCommitted = { (1000 * mb).toLong() },
            committedPools = { (300 * mb).toLong() to (200 * mb).toLong() },
        )
        assertEquals(
            500.0,
            registry
                .read()["process.offHeapGapMb"]!!
                .jsonPrimitive.content
                .toDouble(),
        )
    }

    @Test
    fun `committedMb is the process figure in MB`() {
        val registry = MetricRegistry()
        registerOffHeap(
            registry,
            processCommitted = { (1000 * mb).toLong() },
            committedPools = { (300 * mb).toLong() to (200 * mb).toLong() },
        )
        assertEquals(
            1000.0,
            registry
                .read()["process.committedMb"]!!
                .jsonPrimitive.content
                .toDouble(),
        )
    }

    @Test
    fun `without process memory both gauges are JSON null, never 0`() {
        val registry = MetricRegistry()
        registerOffHeap(
            registry,
            processCommitted = { null },
            committedPools = { (300 * mb).toLong() to (200 * mb).toLong() },
        )
        val read = registry.read()
        assertEquals(JsonNull, read["process.committedMb"])
        assertEquals(JsonNull, read["process.offHeapGapMb"])
        assertFalse(read["process.committedMb"]!!.jsonPrimitive.content == "0.0")
        assertFalse(read["process.offHeapGapMb"]!!.jsonPrimitive.content == "0.0")
    }

    @Test
    fun `the processMemory capability is false when the OS bean has no committed size`() {
        val registry = MetricRegistry()
        registerOffHeap(registry, supported = false)
        assertEquals(kotlinx.serialization.json.JsonPrimitive(false), registry.capabilitiesJson()["processMemory"])
    }
}
