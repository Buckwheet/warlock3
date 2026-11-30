package warlockfe.warlock3.app

import java.lang.management.ManagementFactory

internal fun readOpenFileDescriptors(): Long? =
    (ManagementFactory.getOperatingSystemMXBean() as? com.sun.management.UnixOperatingSystemMXBean)?.openFileDescriptorCount

internal fun registerOpenHandles(
    registry: MetricRegistry,
    read: () -> Long? = ::readOpenFileDescriptors,
    supported: Boolean = ManagementFactory.getOperatingSystemMXBean() is com.sun.management.UnixOperatingSystemMXBean,
) {
    registry.declareCapability("openHandles", supported)
    registry.gauge("process.openHandles") { read()?.toDouble() }
}
