package warlockfe.warlock3.app

import java.lang.management.BufferPoolMXBean
import java.lang.management.ManagementFactory

private const val MB_BYTES = 1024.0 * 1024.0

internal fun readBufferPools(): List<BufferPoolMXBean> =
    ManagementFactory.getPlatformMXBeans(BufferPoolMXBean::class.java)

internal fun registerBufferPools(
    registry: MetricRegistry,
    pools: () -> List<BufferPoolMXBean> = ::readBufferPools,
) {
    registry.declareCapability("bufferPools", pools().isNotEmpty())
    for (name in listOf("direct", "mapped")) {
        val pool = { pools().firstOrNull { it.name == name } }
        registry.gauge("buffers.$name.capacityMb") { pool()?.let { it.totalCapacity / MB_BYTES } }
        registry.gauge("buffers.$name.count") { pool()?.count?.toDouble() }
    }
}
