package warlockfe.warlock3.core.prefs.repositories

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import kotlinx.io.files.Path
import kotlinx.io.files.SystemFileSystem
import warlockfe.warlock3.core.prefs.config.ClientConfigStore
import warlockfe.warlock3.core.prefs.config.ConnectionConfig
import warlockfe.warlock3.core.prefs.config.toStoredConnection
import warlockfe.warlock3.core.prefs.dao.AccountDao
import warlockfe.warlock3.core.prefs.models.AccountEntity
import warlockfe.warlock3.core.sge.ConnectionProtocol
import warlockfe.warlock3.core.sge.ConnectionProxySettings
import java.nio.file.Files
import kotlin.io.path.deleteRecursively
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class ConnectionLichVmModeTest {
    private val fs = SystemFileSystem
    private lateinit var dir: Path

    @BeforeTest
    fun setUp() {
        dir = Path(Files.createTempDirectory("connection-lichvm-mode-test").toAbsolutePath().toString())
    }

    @OptIn(kotlin.io.path.ExperimentalPathApi::class)
    @AfterTest
    fun tearDown() {
        java.nio.file.Path
            .of(dir.toString())
            .deleteRecursively()
    }

    private suspend fun store() = ClientConfigStore(dir.toString(), fs).also { it.load() }

    private suspend fun connectionRepository(store: ClientConfigStore) = ConnectionRepository(store, NoopAccountDao)

    @Test
    fun enablingLichVmPersistsAndDisablesTheProxyButKeepsItsDetails() =
        runBlocking {
            val store = store()
            connectionRepository(store).save("acct", "Tholan", "GS4", "Tholan")
            ConnectionSettingsRepository(store).saveProxySettings(
                "gs4:tholan",
                ConnectionProxySettings(
                    enabled = true,
                    launchCommand = "lich",
                    host = "127.0.0.1",
                    port = "1000",
                ),
            )

            connectionRepository(store).saveLichVmMode("gs4:tholan", true)

            val reopened = store()
            val connection = reopened.currentConnections().connections.single()
            assertTrue(connection.lichVm)
            assertFalse(connection.proxyEnabled)
            assertEquals("lich", connection.proxyLaunchCommand)
            assertEquals("127.0.0.1", connection.proxyHost)
            assertEquals("1000", connection.proxyPort)

            val stored = connection.toStoredConnection(null)
            assertTrue(stored.lichVm)
            assertFalse(stored.proxySettings.enabled)
            assertEquals("lich", stored.proxySettings.launchCommand)
        }

    @Test
    fun disablingLichVmClearsTheFlag() =
        runBlocking {
            val store = store()
            connectionRepository(store).save("acct", "Tholan", "GS4", "Tholan")
            connectionRepository(store).saveLichVmMode("gs4:tholan", true)

            connectionRepository(store).saveLichVmMode("gs4:tholan", false)

            assertFalse(
                store()
                    .currentConnections()
                    .connections
                    .single()
                    .lichVm,
            )
        }

    @Test
    fun savingProxySettingsCannotEnableAProxyOnALichVmConnection() =
        runBlocking {
            val store = store()
            connectionRepository(store).save("acct", "Tholan", "GS4", "Tholan")
            connectionRepository(store).saveLichVmMode("gs4:tholan", true)

            ConnectionSettingsRepository(store).saveProxySettings(
                "gs4:tholan",
                ConnectionProxySettings(
                    enabled = true,
                    launchCommand = "lich",
                    host = null,
                    port = null,
                ),
            )

            val connection = store().currentConnections().connections.single()
            assertTrue(connection.lichVm)
            assertFalse(connection.proxyEnabled)
            assertEquals("lich", connection.proxyLaunchCommand)
        }

    @Test
    fun mudMobileAndTelnetConnectionsRefuseLichVmMode() =
        runBlocking {
            val store = store()
            store.mutateConnections { registry ->
                registry.copy(
                    connections =
                        listOf(
                            ConnectionConfig(id = "mud:one", name = "Mud", mudMobile = true),
                            ConnectionConfig(
                                id = "telnet:two",
                                name = "Telnet",
                                protocol = ConnectionProtocol.TELNET.configValue,
                                host = "mud.example.com",
                                port = 4000,
                            ),
                        ),
                )
            }
            val repo = connectionRepository(store)

            repo.saveLichVmMode("mud:one", true)
            repo.saveLichVmMode("telnet:two", true)

            val connections = store().currentConnections().connections
            assertFalse(connections.first { it.id == "mud:one" }.lichVm)
            assertFalse(connections.first { it.id == "telnet:two" }.lichVm)
        }
}

private object NoopAccountDao : AccountDao {
    override suspend fun getAll(): List<AccountEntity> = emptyList()

    override fun observeAll(): Flow<List<AccountEntity>> = flowOf(emptyList())

    override suspend fun getByUsername(username: String): AccountEntity? = null

    override suspend fun save(account: AccountEntity) = Unit

    override suspend fun insertIfAbsent(account: AccountEntity) = Unit

    override suspend fun delete(username: String) = Unit
}
