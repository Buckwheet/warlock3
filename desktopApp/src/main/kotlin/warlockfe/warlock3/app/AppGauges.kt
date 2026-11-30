package warlockfe.warlock3.app

import coil3.PlatformContext
import coil3.SingletonImageLoader
import coil3.annotation.DelicateCoilApi

private const val BYTES_PER_MEGABYTE = 1048576.0

@OptIn(DelicateCoilApi::class)
internal fun readCoilCacheBytes(): Long? =
    runCatching { SingletonImageLoader.get(PlatformContext.INSTANCE).memoryCache?.size }.getOrNull()

internal fun registerAppGauges(
    registry: MetricRegistry,
    imageCacheBytes: () -> Long? = ::readCoilCacheBytes,
    openLoggers: () -> Int?,
) {
    registry.declareCapability("imageCache", true)
    registry.declareCapability("openLoggers", true)
    registry.gauge("images.coilCacheMb") { imageCacheBytes()?.let { it / BYTES_PER_MEGABYTE } }
    registry.gauge("loggers.open") { openLoggers()?.toDouble() }
}
