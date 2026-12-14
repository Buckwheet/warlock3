package warlockfe.warlock3.compose

import co.touchlab.kermit.Logger
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import java.nio.file.Files
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.time.Duration.Companion.seconds

class SkinObserverTest {
    private lateinit var dir: java.nio.file.Path

    @BeforeTest
    fun setUp() {
        dir = Files.createTempDirectory("skin-observer-test")
    }

    @AfterTest
    fun tearDown() {
        deleteTestDir(dir)
    }

    @Test
    fun malformedSkinSetsLoadError() =
        runBlocking {
            val container = testAppContainer(dir, Dispatchers.IO)
            container.observeSkin(Logger.withTag("SkinObserverTest")) { path ->
                if (path == "broken") "not a skin".encodeToByteArray() else null
            }

            container.clientSettings.putSkinFile("broken")

            val error =
                withTimeout(5.seconds) {
                    container.skinLoadError.filterNotNull().first()
                }
            assertNotNull(error)
            Unit
        }

    @Test
    fun skinFileReadFailureSetsLoadError() =
        runBlocking {
            val container = testAppContainer(dir, Dispatchers.IO)
            container.observeSkin(Logger.withTag("SkinObserverTest")) {
                throw IllegalStateException("cannot read skin")
            }

            container.clientSettings.putSkinFile("unreadable")

            val error =
                withTimeout(5.seconds) {
                    container.skinLoadError.filterNotNull().first()
                }
            assertNotNull(error)
            Unit
        }

    @Test
    fun validSkinAfterMalformedClearsLoadError() =
        runBlocking {
            val container = testAppContainer(dir, Dispatchers.IO)
            container.observeSkin(Logger.withTag("SkinObserverTest")) { path ->
                when (path) {
                    "broken" -> "not a skin".encodeToByteArray()
                    "good" -> "{}".encodeToByteArray()
                    else -> null
                }
            }

            container.clientSettings.putSkinFile("broken")
            withTimeout(5.seconds) {
                container.skinLoadError.filterNotNull().first()
            }

            container.clientSettings.putSkinFile("good")
            withTimeout(5.seconds) {
                container.skinLoadError.filter { it == null }.first()
            }
            assertNull(container.skinLoadError.value)
            Unit
        }
}
