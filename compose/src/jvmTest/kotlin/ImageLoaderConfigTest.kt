import coil3.ImageLoader
import coil3.PlatformContext
import coil3.SingletonImageLoader
import coil3.annotation.DelicateCoilApi
import warlockfe.warlock3.compose.util.buildWarlockImageLoader
import warlockfe.warlock3.compose.util.configureWarlockImageLoader
import kotlin.test.Test
import kotlin.test.assertEquals

@OptIn(DelicateCoilApi::class)
class ImageLoaderConfigTest {
    @Test
    fun buildWarlockImageLoaderBoundsMemoryCache() {
        val loader = buildWarlockImageLoader(PlatformContext.INSTANCE)
        try {
            assertEquals(32L * 1024 * 1024, loader.memoryCache?.maxSize)
        } finally {
            loader.shutdown()
        }
    }

    @Test
    fun configureWarlockImageLoaderConfiguresSingleton() {
        SingletonImageLoader.reset()
        var loader: ImageLoader? = null
        try {
            configureWarlockImageLoader()
            loader = SingletonImageLoader.get(PlatformContext.INSTANCE)
            assertEquals(32L * 1024 * 1024, loader.memoryCache?.maxSize)
        } finally {
            loader?.shutdown()
            SingletonImageLoader.reset()
        }
    }
}
