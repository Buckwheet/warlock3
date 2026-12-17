package warlockfe.warlock3.core.prefs.repositories

import kotlinx.coroutines.runBlocking
import kotlinx.io.buffered
import kotlinx.io.files.Path
import kotlinx.io.files.SystemFileSystem
import kotlinx.io.writeString
import warlockfe.warlock3.core.prefs.config.ClientConfigStore
import warlockfe.warlock3.core.prefs.config.toStoredConnection
import warlockfe.warlock3.core.sge.ConnectionProxySettings
import java.nio.file.Files
import kotlin.io.path.deleteRecursively
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** `disableGtk` persists through connections.toml and the config mapper. */
class ConnectionProxySettingsPersistenceTest {
    private val fs = SystemFileSystem
    private lateinit var dir: Path

    @BeforeTest
    fun setUp() {
        dir = Path(Files.createTempDirectory("proxy-disable-gtk-test").toAbsolutePath().toString())
    }

    @OptIn(kotlin.io.path.ExperimentalPathApi::class)
    @AfterTest
    fun tearDown() {
        java.nio.file.Path
            .of(dir.toString())
            .deleteRecursively()
    }

    private suspend fun store(): ClientConfigStore = ClientConfigStore(dir.toString(), fs).also { it.load() }

    @Test
    fun connectionSettingsRepositoryRoundTripsDisableGtk() =
        runBlocking {
            val settings =
                ConnectionProxySettings(
                    enabled = true,
                    launchCommand = "lich",
                    host = "127.0.0.1",
                    port = "1000",
                    disableGtk = true,
                )
            ConnectionSettingsRepository(store()).saveProxySettings("gs4:tholan", settings)
            val reloaded = store()
            assertEquals(settings, ConnectionSettingsRepository(reloaded).getProxySettings("gs4:tholan"))
            // The mapper used to build a StoredConnection must carry the flag too.
            val config = reloaded.currentConnections().connections.single()
            assertTrue(config.toStoredConnection(null).proxySettings.disableGtk)
        }

    @Test
    fun disableGtkDefaultsToFalseWhenOmitted() =
        runBlocking {
            val path = Path(dir, "connections.toml")
            fs.createDirectories(dir)
            fs.sink(path).buffered().use {
                it.writeString(
                    """
                    [[connections]]
                    id = "gs4:tholan"
                    proxyEnabled = true
                    proxyLaunchCommand = "lich"
                    """.trimIndent(),
                )
            }
            val settings = ConnectionSettingsRepository(store()).getProxySettings("gs4:tholan")
            assertTrue(settings.enabled)
            assertFalse(settings.disableGtk)
        }
}
