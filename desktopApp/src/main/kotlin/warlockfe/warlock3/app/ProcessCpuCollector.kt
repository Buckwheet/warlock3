package warlockfe.warlock3.app

import java.lang.management.ManagementFactory

/** JDK value in 0..1, or null when the JDK reports it unavailable (negative). */
internal fun cpuLoadOrNull(raw: Double): Double? = raw.takeIf { it >= 0.0 }

internal fun readJdkProcessCpuLoad(): Double? =
    (ManagementFactory.getOperatingSystemMXBean() as? com.sun.management.OperatingSystemMXBean)?.let { cpuLoadOrNull(it.processCpuLoad) }

internal fun isJdkOperatingSystemBean(): Boolean =
    ManagementFactory.getOperatingSystemMXBean() is com.sun.management.OperatingSystemMXBean

internal fun registerProcessCpu(
    registry: MetricRegistry,
    read: () -> Double? = ::readJdkProcessCpuLoad,
    supported: Boolean = isJdkOperatingSystemBean(),
) {
    registry.declareCapability("processCpu", supported)
    registry.gauge("process.cpuLoad") { read() }
}
