package warlockfe.warlock3.app

/** Caps Skiko's off-heap GPU resource cache unless the environment sets its own limit. */
internal const val GPU_RESOURCE_CACHE_LIMIT_PROPERTY = "skiko.gpu.resourceCacheLimit"
internal const val GPU_RESOURCE_CACHE_LIMIT = "64M"

internal fun applyNativeMemoryLimits(
    getProperty: (String) -> String? = System::getProperty,
    setProperty: (String, String) -> Unit = { key, value -> System.setProperty(key, value) },
): Boolean {
    if (getProperty(GPU_RESOURCE_CACHE_LIMIT_PROPERTY) != null) return false
    setProperty(GPU_RESOURCE_CACHE_LIMIT_PROPERTY, GPU_RESOURCE_CACHE_LIMIT)
    return true
}
