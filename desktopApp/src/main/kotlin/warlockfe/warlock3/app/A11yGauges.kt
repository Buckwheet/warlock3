package warlockfe.warlock3.app

import kotlinx.serialization.json.JsonPrimitive

/** The accessibility walk switch as a gauge: 1 active, 0 not, -1 unreadable. Registers only; never reads at construction. */
internal class A11yGauges(
    registry: MetricRegistry,
    read: () -> Int = ::readNativeA11yActive,
) {
    init {
        registry.jsonGauge("a11y.active") { JsonPrimitive(guardedA11y(read)) }
    }
}

/** Any failure reads as -1 and never escapes to the sampler. */
internal fun guardedA11y(read: () -> Int): Int =
    try {
        read()
    } catch (ignored: Throwable) {
        -1
    }

/** true is 1, false is 0, anything else (null, a non-Boolean) is -1. */
internal fun a11yFlag(active: Any?): Int =
    when (active) {
        true -> 1
        false -> 0
        else -> -1
    }

/** Reflection, so no compile-time dependency on the library's member visibility. Runs on the sampler thread only. */
internal fun readNativeA11yActive(): Int = readStaticBoolean("dev.nucleusframework.window.tao.ffi.NativeTaoBridge", "nativeA11yIsActive")

/** Invokes a static boolean method by name, non-public included. Any failure reads as -1. */
internal fun readStaticBoolean(
    className: String,
    methodName: String,
): Int =
    try {
        val method = Class.forName(className).getDeclaredMethod(methodName)
        method.isAccessible = true
        a11yFlag(method.invoke(null))
    } catch (ignored: Throwable) {
        -1
    }
