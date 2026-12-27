package warlockfe.warlock3.app

/**
 * Nucleus starts Skiko with a 256 MiB GPU resource cache unless `skiko.gpu.resourceCacheLimit` is
 * set. That cache holds Skia GPU textures (glyph atlases, layers, images) off the JVM heap, so cap
 * it before any Skiko class initialises. An explicit environment value is kept.
 */
internal const val GPU_RESOURCE_CACHE_LIMIT_PROPERTY: String = "skiko.gpu.resourceCacheLimit"

/** Skiko accepts K, M or G after the number. */
internal const val GPU_RESOURCE_CACHE_LIMIT: String = "64M"

internal fun applyNativeMemoryLimits(
    getProperty: (String) -> String? = System::getProperty,
    setProperty: (String, String) -> Unit = { key, value -> System.setProperty(key, value) },
): Boolean {
    if (getProperty(GPU_RESOURCE_CACHE_LIMIT_PROPERTY) != null) return false
    setProperty(GPU_RESOURCE_CACHE_LIMIT_PROPERTY, GPU_RESOURCE_CACHE_LIMIT)
    return true
}
