package warlockfe.warlock3.core.prefs.repositories

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import kotlinx.io.files.Path
import kotlinx.io.files.SystemFileSystem
import warlockfe.warlock3.core.prefs.config.CharacterConfigStore
import warlockfe.warlock3.core.prefs.config.ClientConfigStore
import warlockfe.warlock3.core.prefs.config.toStoredConnection
import warlockfe.warlock3.core.prefs.dao.AccountDao
import warlockfe.warlock3.core.prefs.dao.CharacterSettingDao
import warlockfe.warlock3.core.prefs.dao.ClientSettingDao
import warlockfe.warlock3.core.prefs.dao.ScriptDirDao
import warlockfe.warlock3.core.prefs.dao.WindowSettingsDao
import warlockfe.warlock3.core.prefs.export.ConnectionExport
import warlockfe.warlock3.core.prefs.export.WarlockExport
import warlockfe.warlock3.core.prefs.models.AccountEntity
import warlockfe.warlock3.core.prefs.models.CharacterSettingEntity
import warlockfe.warlock3.core.prefs.models.ClientSettingEntity
import warlockfe.warlock3.core.prefs.models.ScriptDirEntity
import warlockfe.warlock3.core.prefs.models.WindowSettingsEntity
import warlockfe.warlock3.core.sge.ConnectionProxySettings
import java.nio.file.Files
import kotlin.io.path.deleteRecursively
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * An export carries no credentials, so import rebuilds the account rows from the connections that
 * name them. It must add missing accounts without disturbing the passwords already on this machine.
 */
class ExportImportAccountTest {
    private val fs = SystemFileSystem
    private lateinit var dir: Path
    private lateinit var configDir: String
    private lateinit var accountDao: FakeAccountDao

    @BeforeTest
    fun setUp() {
        dir = Path(Files.createTempDirectory("export-account-test").toAbsolutePath().toString())
        configDir = dir.toString()
        accountDao = FakeAccountDao()
    }

    @OptIn(kotlin.io.path.ExperimentalPathApi::class)
    @AfterTest
    fun tearDown() {
        java.nio.file.Path
            .of(dir.toString())
            .deleteRecursively()
    }

    @Test
    fun import_leavesAnAlreadySavedPasswordAlone() =
        runBlocking {
            accountDao.save(AccountEntity(username = "someuser", password = "hunter2"))

            newRepository().importFull(exportWithConnections("someuser"), resolutions = emptyMap())

            assertEquals("hunter2", accountDao.getByUsername("someuser")?.password)
        }

    @Test
    fun import_registersAccountsNamedByConnections() =
        runBlocking {
            newRepository().importFull(exportWithConnections("newuser"), resolutions = emptyMap())

            val account = accountDao.getByUsername("newuser")
            assertTrue(account != null, "the connection's account should have been registered")
            assertNull(account.password, "a restored account has no password until the user logs in")
        }

    @Test
    fun import_registersEachUsernameOnceAndSkipsBlankOnes() =
        runBlocking {
            newRepository().importFull(
                exportWithConnections("someuser", "someuser", ""),
                resolutions = emptyMap(),
            )

            assertEquals(listOf("someuser"), accountDao.getAll().map { it.username })
        }

    @Test
    fun exportImportRoundTripsDisableGtk() =
        runBlocking {
            val settings =
                ConnectionProxySettings(
                    enabled = true,
                    launchCommand = "lich",
                    host = "127.0.0.1",
                    port = "1000",
                    disableGtk = true,
                )
            val sourceStore = loadedStore()
            ConnectionSettingsRepository(sourceStore).saveProxySettings("gs4:tholan", settings)

            val export = newRepository(sourceStore).getExport()
            assertEquals("true", export.connections.single().settings["proxyDisableGtk"])

            val targetDir = Path(dir, "target")
            fs.createDirectories(targetDir)
            newRepository(loadedStore(targetDir.toString())).importFull(export, resolutions = emptyMap())

            val reopened = loadedStore(targetDir.toString())
            assertEquals(settings, ConnectionSettingsRepository(reopened).getProxySettings("gs4:tholan"))
            assertEquals(
                settings,
                reopened
                    .currentConnections()
                    .connections
                    .single()
                    .toStoredConnection(null)
                    .proxySettings,
            )
        }

    @Test
    fun importDefaultsDisableGtkToFalseWhenOmitted() =
        runBlocking {
            val export = exportWithConnections("tholan")
            val targetDir = Path(dir, "target")
            fs.createDirectories(targetDir)
            newRepository(loadedStore(targetDir.toString())).importFull(export, resolutions = emptyMap())

            val imported = ConnectionSettingsRepository(loadedStore(targetDir.toString())).getProxySettings("gs4:char0")
            assertTrue(imported.enabled)
            assertEquals("lich", imported.launchCommand)
            assertFalse(imported.disableGtk)
        }

    @Test
    fun exportOmitsLichVmCredentialsAndImportPreservesLocalToken() =
        runBlocking {
            val sourceStore = loadedStore()
            sourceStore.mutateClient {
                it.copy(
                    lichVmBaseUrl = "https://private.example.com",
                    lichVmControlToken = "sensitive-control-token",
                )
            }

            val export = newRepository(sourceStore).getExport()
            assertTrue(export.settings.values.none { it.contains("sensitive-control-token") })
            assertTrue(export.settings.values.none { it.contains("private.example.com") })
            assertTrue("lichVmControlToken" !in export.settings)
            assertTrue("lichVmBaseUrl" !in export.settings)

            val targetDir = Path(dir, "target")
            fs.createDirectories(targetDir)
            val targetStore = loadedStore(targetDir.toString())
            targetStore.mutateClient {
                it.copy(
                    lichVmBaseUrl = "https://local.example.com",
                    lichVmControlToken = "local-control-token",
                )
            }
            val incoming =
                export.copy(
                    settings =
                        export.settings +
                            mapOf(
                                "lichVmBaseUrl" to "https://attacker.example.com",
                                "lichVmControlToken" to "attacker-token",
                            ),
                )
            ExportRepository(
                accountDao = accountDao,
                characterSettingDao = UnusedCharacterSettingDao,
                clientSettingDao = RecordingClientSettingDao,
                scriptDirDao = UnusedScriptDirDao,
                windowSettingsDao = UnusedWindowSettingsDao,
                characterConfigStore = CharacterConfigStore(configDir, fs),
                clientConfigStore = targetStore,
            ).importFull(incoming, resolutions = emptyMap())

            val reopened = loadedStore(targetDir.toString()).currentClient()
            assertEquals("https://local.example.com", reopened.lichVmBaseUrl)
            assertEquals("local-control-token", reopened.lichVmControlToken)
        }

    @Test
    fun exportImportRoundTripsLichVmConnectionMode() =
        runBlocking {
            val sourceStore = loadedStore()
            sourceStore.mutateConnections { registry ->
                registry.copy(
                    connections =
                        registry.connections +
                            warlockfe.warlock3.core.prefs.config.ConnectionConfig(
                                id = "gs4:tholan",
                                name = "Tholan",
                                username = "acct",
                                gameCode = "GS4",
                                character = "Tholan",
                                lichVm = true,
                            ),
                )
            }

            val export = newRepository(sourceStore).getExport()
            assertEquals("true", export.connections.single().settings["lichVm"])

            val targetDir = Path(dir, "target")
            fs.createDirectories(targetDir)
            newRepository(loadedStore(targetDir.toString())).importFull(export, resolutions = emptyMap())

            val imported = loadedStore(targetDir.toString()).currentConnections().connections.single()
            assertTrue(imported.lichVm)
        }

    private suspend fun loadedStore(targetConfigDir: String = configDir) = ClientConfigStore(targetConfigDir, fs).also { it.load() }

    private fun newRepository(clientConfigStore: ClientConfigStore = ClientConfigStore(configDir, fs)) =
        ExportRepository(
            accountDao = accountDao,
            characterSettingDao = UnusedCharacterSettingDao,
            clientSettingDao = UnusedClientSettingDao,
            scriptDirDao = UnusedScriptDirDao,
            windowSettingsDao = UnusedWindowSettingsDao,
            characterConfigStore = CharacterConfigStore(configDir, fs),
            clientConfigStore = clientConfigStore,
        )

    private fun exportWithConnections(vararg usernames: String) =
        WarlockExport(
            characters = emptyList(),
            connections =
                usernames.mapIndexed { index, username ->
                    ConnectionExport(
                        id = "gs4:char$index",
                        name = "Char $index",
                        username = username,
                        gameCode = "GS4",
                        character = "Char$index",
                        settings = mapOf("proxyEnabled" to "true", "proxyLaunchCommand" to "lich"),
                    )
                },
            settings = emptyMap(),
        )
}

private class FakeAccountDao : AccountDao {
    private val accounts = mutableMapOf<String, AccountEntity>()

    override suspend fun getAll(): List<AccountEntity> = accounts.values.toList()

    override fun observeAll(): Flow<List<AccountEntity>> = flowOf(accounts.values.toList())

    override suspend fun getByUsername(username: String): AccountEntity? = accounts[username]

    override suspend fun save(account: AccountEntity) {
        accounts[account.username] = account
    }

    override suspend fun insertIfAbsent(account: AccountEntity) {
        accounts.putIfAbsent(account.username, account)
    }

    override suspend fun delete(username: String) {
        accounts.remove(username)
    }
}

private object UnusedCharacterSettingDao : CharacterSettingDao {
    override suspend fun getByKey(
        key: String,
        characterId: String,
    ): String? = error("unused")

    override fun observeByKey(
        key: String,
        characterId: String,
    ): Flow<String?> = error("unused")

    override suspend fun getByCharacter(characterId: String): List<CharacterSettingEntity> = emptyList()

    override suspend fun save(characterSetting: CharacterSettingEntity) = error("unused")

    override suspend fun insertIfAbsent(characterSetting: CharacterSettingEntity): Long = error("unused")

    override suspend fun updateIfMatches(
        characterId: String,
        key: String,
        expected: String,
        value: String,
    ): Int = error("unused")

    override suspend fun delete(
        key: String,
        characterId: String,
    ) = error("unused")

    override suspend fun deleteByCharacter(characterId: String) = error("unused")
}

private object UnusedClientSettingDao : ClientSettingDao {
    override suspend fun getAll(): List<ClientSettingEntity> = error("unused")

    override suspend fun getByKey(key: String): String? = error("unused")

    override fun observeByKey(key: String): Flow<String?> = error("unused")

    override suspend fun removeByKey(key: String) = error("unused")

    override suspend fun save(entity: ClientSettingEntity) = error("unused")
}

private object RecordingClientSettingDao : ClientSettingDao {
    private val saved = mutableListOf<ClientSettingEntity>()

    override suspend fun getAll(): List<ClientSettingEntity> = saved.toList()

    override suspend fun getByKey(key: String): String? = saved.lastOrNull { it.key == key }?.value

    override fun observeByKey(key: String): Flow<String?> = flowOf(saved.lastOrNull { it.key == key }?.value)

    override suspend fun removeByKey(key: String) {
        saved.removeAll { it.key == key }
    }

    override suspend fun save(entity: ClientSettingEntity) {
        saved += entity
    }
}

private object UnusedScriptDirDao : ScriptDirDao {
    override fun observeByCharacter(characterId: String): Flow<List<String>> = error("unused")

    override suspend fun getByCharacterWithGlobal(characterId: String): List<String> = error("unused")

    override suspend fun getByCharacter(characterId: String): List<String> = emptyList()

    override suspend fun save(scriptDir: ScriptDirEntity) = error("unused")

    override suspend fun delete(
        characterId: String,
        path: String,
    ) = error("unused")

    override suspend fun deleteByCharacter(characterId: String) = error("unused")
}

private object UnusedWindowSettingsDao : WindowSettingsDao {
    override fun observeByCharacter(characterId: String): Flow<List<WindowSettingsEntity>> = error("unused")

    override suspend fun getByCharacter(characterId: String): List<WindowSettingsEntity> = emptyList()

    override suspend fun getByName(
        characterId: String,
        name: String,
    ): WindowSettingsEntity? = error("unused")

    override suspend fun deleteByCharacter(characterId: String) = error("unused")

    override suspend fun save(windowSettings: WindowSettingsEntity) = error("unused")

    override suspend fun openWindow(
        characterId: String,
        name: String,
    ) = error("unused")

    override suspend fun closeWindow(
        characterId: String,
        name: String,
    ) = error("unused")
}
