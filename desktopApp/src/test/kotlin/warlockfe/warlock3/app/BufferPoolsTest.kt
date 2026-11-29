package warlockfe.warlock3.app

import java.lang.management.BufferPoolMXBean
import javax.management.ObjectName
import kotlin.test.Test
import kotlin.test.assertTrue

private class FakeBufferPool(
    private val poolName: String,
    private val capacity: Long,
    private val countValue: Long,
) : BufferPoolMXBean {
    override fun getName() = poolName

    override fun getCount() = countValue

    override fun getTotalCapacity() = capacity

    override fun getMemoryUsed() = 0L

    override fun getObjectName(): ObjectName? = null
}

class BufferPoolsTest {
    @Test
    fun `the direct pool reports its capacity in MB and its count`() {
        val pools = listOf(FakeBufferPool("direct", 2L * 1024 * 1024, 7))
        val registry = MetricRegistry()
        registerBufferPools(registry) { pools }
        val snapshot = registry.snapshotJson()
        assertTrue(snapshot.toString().contains("\"buffers.direct.capacityMb\":2.0"), snapshot.toString())
        assertTrue(snapshot.toString().contains("\"buffers.direct.count\":7.0"), snapshot.toString())
    }

    @Test
    fun `a missing mapped pool reads JSON null, never 0`() {
        val pools = listOf(FakeBufferPool("direct", 1024L, 1))
        val registry = MetricRegistry()
        registerBufferPools(registry) { pools }
        val snapshot = registry.snapshotJson()
        assertTrue(snapshot.toString().contains("\"buffers.mapped.capacityMb\":null"), snapshot.toString())
        assertTrue(snapshot.toString().contains("\"buffers.mapped.count\":null"), snapshot.toString())
        assertTrue(!snapshot.toString().contains("\"buffers.mapped.capacityMb\":0.0"), snapshot.toString())
        assertTrue(!snapshot.toString().contains("\"buffers.mapped.count\":0.0"), snapshot.toString())
    }

    @Test
    fun `the bufferPools capability is false when no pool is listed`() {
        val registry = MetricRegistry()
        registerBufferPools(registry) { emptyList() }
        assertTrue(registry.capabilitiesJson().toString().contains("bufferPools"), registry.capabilitiesJson().toString())
        assertTrue(registry.capabilitiesJson()["bufferPools"].toString().contains("false"), registry.capabilitiesJson().toString())
    }
}
