package warlockfe.warlock3.app

import java.lang.management.ManagementFactory

/** JDK value in 0..1, or null when the JDK reports it unavailable (negative). */
internal fun cpuLoadOrNull(raw: Double): Double? = raw.takeIf { it >= 0.0 }

internal fun readJdkProcessCpuLoad(): Double? =
    (ManagementFactory.getOperatingSystemMXBean() as? com.sun.management.OperatingSystemMXBean)?.let { cpuLoadOrNull(it.processCpuLoad) }

/** Process CPU as a percentage of all cores (0..100), or null when the platform reports it unavailable. */
internal fun readProcessCpuPct(read: () -> Double? = ::readJdkProcessCpuLoad): Double? =
    runCatching { read()?.let(::cpuLoadPctOrNull) }.getOrNull()

internal fun cpuLoadPctOrNull(raw: Double): Double? = cpuLoadOrNull(raw)?.takeIf { it.isFinite() }?.times(100.0)

internal fun isJdkOperatingSystemBean(): Boolean = ManagementFactory.getOperatingSystemMXBean() is com.sun.management.OperatingSystemMXBean

internal fun registerProcessCpu(
    registry: MetricRegistry,
    read: () -> Double? = ::readJdkProcessCpuLoad,
    supported: Boolean = isJdkOperatingSystemBean(),
) {
    registry.declareCapability("processCpu", supported)
    registry.gauge("process.cpuLoad") { read() }
}
