package warlockfe.warlock3.compose.util

import coil3.ImageLoader
import coil3.PlatformContext
import coil3.SingletonImageLoader
import coil3.memory.MemoryCache

/** Upper bound for Coil's in-memory image cache, shared by every platform entry point. */
const val WARLOCK_IMAGE_MEMORY_CACHE_BYTES = 32L * 1024 * 1024

fun buildWarlockImageLoader(context: PlatformContext): ImageLoader =
    ImageLoader
        .Builder(context)
        .memoryCache {
            MemoryCache
                .Builder()
                .maxSizeBytes(WARLOCK_IMAGE_MEMORY_CACHE_BYTES)
                .build()
        }.build()

fun configureWarlockImageLoader() {
    SingletonImageLoader.setSafe(::buildWarlockImageLoader)
}
