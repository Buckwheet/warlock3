package warlockfe.warlock3.core.prefs.config

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import kotlinx.io.buffered
import kotlinx.io.files.Path
import kotlinx.io.files.SystemFileSystem
import kotlinx.io.readByteArray
import kotlinx.io.writeString
import warlockfe.warlock3.core.prefs.LichVmSettings
import warlockfe.warlock3.core.prefs.SettingsProblems
import warlockfe.warlock3.core.prefs.dao.ClientSettingDao
import warlockfe.warlock3.core.prefs.models.ClientSettingEntity
import warlockfe.warlock3.core.prefs.repositories.ClientSettingRepository
import warlockfe.warlock3.core.util.WarlockDirs
import java.nio.file.Files
import kotlin.io.path.deleteRecursively
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class LichVmSettingsConfigTest {
    private lateinit var dir: Path

    @BeforeTest
    fun setUp() {
        dir = Path(Files.createTempDirectory("lichvm-settings-config-test").toAbsolutePath().toString())
    }

    @OptIn(kotlin.io.path.ExperimentalPathApi::class)
    @AfterTest
    fun tearDown() {
        java.nio.file.Path
            .of(dir.toString())
            .deleteRecursively()
    }

    private suspend fun store() = ClientConfigStore(dir.toString(), SystemFileSystem).also { it.load() }

    private suspend fun repository(store: ClientConfigStore) =
        ClientSettingRepository(
            clientSettingDao = UnusedClientSettingDaoForLichVm,
            clientConfigStore = store,
            warlockDirs =
                WarlockDirs(
                    homeDir = dir.toString(),
                    dataDir = dir.toString(),
                    configDir = dir.toString(),
                    logDir = dir.toString(),
                ),
            settingsProblems = SettingsProblems(dir.toString()),
        )

    @Test
    fun legacyConfigurationDefaultsToEmptyLichVmSettings() =
        runBlocking {
            val path = Path(dir, "client.toml")
            SystemFileSystem.sink(path).buffered().use { it.writeString("scrollback = 1000\n") }

            val loaded = store()
            assertEquals(LichVmSettings(), repository(loaded).getLichVmSettings())
            assertFalse(repository(loaded).getLichVmSettings().isConfigured)
        }

    @Test
    fun urlAndTokenSurviveStoreReopen() =
        runBlocking {
            val result =
                repository(store()).saveLichVmSettings(
                    LichVmSettings(
                        baseUrl = "https://lich.example.com/api/",
                        controlToken = "secret-control-token",
                    ),
                )
            assertTrue(result.isSuccess)
            assertEquals(
                LichVmSettings("https://lich.example.com/api", "secret-control-token"),
                result.getOrThrow(),
            )

            val reopened = repository(store())
            assertEquals(
                LichVmSettings("https://lich.example.com/api", "secret-control-token"),
                reopened.getLichVmSettings(),
            )
            val raw = SystemFileSystem.source(Path(dir, "client.toml")).buffered().use { it.readByteArray().decodeToString() }
            assertTrue(raw.contains("secret-control-token"), "the token should be persisted in client.toml")
        }

    @Test
    fun changingOtherSettingsPreservesLichVmCredentials() =
        runBlocking {
            val repo = repository(store())
            repo.saveLichVmSettings(LichVmSettings("https://lich.example.com", "secret-control-token")).getOrThrow()
            repo.putShowNewTabUberBar(true)

            val reopened = repository(store())
            assertEquals(
                LichVmSettings("https://lich.example.com", "secret-control-token"),
                reopened.getLichVmSettings(),
            )
            assertTrue(reopened.currentShowNewTabUberBar())
        }

    @Test
    fun sameOriginPathChangeKeepsSavedToken() =
        runBlocking {
            val repo = repository(store())
            repo.saveLichVmSettings(LichVmSettings("https://lich.example.com", "secret-control-token")).getOrThrow()

            val saved =
                repo
                    .saveLichVmSettings(LichVmSettings("https://lich.example.com/deployment/", "secret-control-token"))
                    .getOrThrow()

            assertEquals("https://lich.example.com/deployment", saved.baseUrl)
            assertEquals("secret-control-token", saved.controlToken)
        }

    @Test
    fun changingOriginWithUnchangedTokenRequiresReentry() =
        runBlocking {
            val repo = repository(store())
            repo.saveLichVmSettings(LichVmSettings("https://one.example.com", "secret-control-token")).getOrThrow()

            val saved =
                repo
                    .saveLichVmSettings(LichVmSettings("https://two.example.com", "secret-control-token"))
                    .getOrThrow()

            assertEquals("https://two.example.com", saved.baseUrl)
            assertEquals("", saved.controlToken)
            assertEquals("", repository(store()).getLichVmSettings().controlToken)

            val retried =
                repo
                    .saveLichVmSettings(LichVmSettings("https://two.example.com", "new-control-token"))
                    .getOrThrow()
            assertEquals("new-control-token", retried.controlToken)
            assertEquals("new-control-token", repository(store()).getLichVmSettings().controlToken)
        }

    @Test
    fun clearingUrlClearsItsBoundTokenOnDisk() =
        runBlocking {
            val repo = repository(store())
            repo.saveLichVmSettings(LichVmSettings("https://lich.example.com", "secret-control-token")).getOrThrow()

            val cleared =
                repo
                    .saveLichVmSettings(LichVmSettings(baseUrl = "", controlToken = "secret-control-token"))
                    .getOrThrow()

            assertEquals(LichVmSettings(), cleared)
            assertEquals(LichVmSettings(), repository(store()).getLichVmSettings())
        }

    @Test
    fun invalidUrlIsRejectedWithoutChangingStoredSettings() =
        runBlocking {
            val repo = repository(store())
            repo.saveLichVmSettings(LichVmSettings("https://lich.example.com", "secret-control-token")).getOrThrow()

            val result =
                repo.saveLichVmSettings(LichVmSettings("http://remote.example.com", "other-token"))

            assertTrue(result.isFailure)
            assertEquals(
                LichVmSettings("https://lich.example.com", "secret-control-token"),
                repository(store()).getLichVmSettings(),
            )
        }

    @Test
    fun hostlessUrlWithPortIsRejectedWithoutChangingStoredSettings() =
        runBlocking {
            val repo = repository(store())
            repo.saveLichVmSettings(LichVmSettings("https://lich.example.com", "secret-control-token")).getOrThrow()

            assertTrue(repo.saveLichVmSettings(LichVmSettings("https://:8443", "other-token")).isFailure)
            assertTrue(repo.saveLichVmSettings(LichVmSettings("http://:8080", "other-token")).isFailure)
            assertEquals(
                LichVmSettings("https://lich.example.com", "secret-control-token"),
                repository(store()).getLichVmSettings(),
            )
        }

    @Test
    fun staleDraftChangingOnlyUrlAfterTokenRotationClearsToken() =
        runBlocking {
            val repo = repository(store())
            repo.saveLichVmSettings(LichVmSettings("https://one.example.com", "old-token")).getOrThrow()

            val firstDraft = repo.getLichVmSettings()
            val secondDraft = repo.getLichVmSettings()

            repo
                .saveLichVmSettings(
                    settings = LichVmSettings("https://one.example.com", "rotated-token"),
                    previousSettings = firstDraft,
                ).getOrThrow()

            val saved =
                repo
                    .saveLichVmSettings(
                        settings = LichVmSettings("https://two.example.com", secondDraft.controlToken),
                        previousSettings = secondDraft,
                    ).getOrThrow()

            assertEquals(LichVmSettings("https://two.example.com", ""), saved)
            assertEquals(LichVmSettings("https://two.example.com", ""), repository(store()).getLichVmSettings())
        }

    @Test
    fun uploadSettingsSurviveStoreReopen() =
        runBlocking {
            val saved =
                LichVmSettings(
                    baseUrl = "https://lich.example.com",
                    controlToken = "secret-control-token",
                    uploadScripts = true,
                    uploadDatabase = true,
                    scriptsDirectoryOverride = "/local/lich/scripts",
                    databasePathOverride = "/local/lich/data/lich.db3",
                )
            repository(store()).saveLichVmSettings(saved).getOrThrow()

            val reopened = repository(store())
            assertEquals(saved, reopened.getLichVmSettings())
            val raw =
                SystemFileSystem.source(Path(dir, "client.toml")).buffered().use {
                    it.readByteArray().decodeToString()
                }
            assertTrue(raw.contains("/local/lich/scripts"))
            assertTrue(raw.contains("/local/lich/data/lich.db3"))
        }

    @Test
    fun changingOtherSettingsPreservesUploadSettings() =
        runBlocking {
            val repo = repository(store())
            repo
                .saveLichVmSettings(
                    LichVmSettings(
                        baseUrl = "https://lich.example.com",
                        controlToken = "secret-control-token",
                        uploadScripts = true,
                        uploadDatabase = false,
                        scriptsDirectoryOverride = "/local/lich/scripts",
                    ),
                ).getOrThrow()
            repo.putShowNewTabUberBar(true)

            val reopened = repository(store())
            val settings = reopened.getLichVmSettings()
            assertTrue(settings.uploadScripts)
            assertFalse(settings.uploadDatabase)
            assertEquals("/local/lich/scripts", settings.scriptsDirectoryOverride)
            assertEquals(null, settings.databasePathOverride)
        }

    @Test
    fun clearingUrlPreservesUploadSettingsOnDisk() =
        runBlocking {
            val repo = repository(store())
            repo
                .saveLichVmSettings(
                    LichVmSettings(
                        baseUrl = "https://lich.example.com",
                        controlToken = "secret-control-token",
                        uploadDatabase = true,
                        databasePathOverride = "/local/lich/data/lich.db3",
                    ),
                ).getOrThrow()

            val cleared =
                repo
                    .saveLichVmSettings(
                        LichVmSettings(
                            baseUrl = "",
                            controlToken = "secret-control-token",
                            uploadDatabase = true,
                            databasePathOverride = "/local/lich/data/lich.db3",
                        ),
                    ).getOrThrow()

            assertEquals("", cleared.baseUrl)
            assertEquals("", cleared.controlToken)
            assertTrue(cleared.uploadDatabase)
            assertEquals("/local/lich/data/lich.db3", cleared.databasePathOverride)
            assertEquals(cleared, repository(store()).getLichVmSettings())
        }

    @Test
    fun disablingUploadRetainsConfiguredPath() =
        runBlocking {
            val repo = repository(store())
            repo
                .saveLichVmSettings(
                    LichVmSettings(
                        baseUrl = "https://lich.example.com",
                        controlToken = "secret-control-token",
                        uploadScripts = true,
                        scriptsDirectoryOverride = "/local/lich/scripts",
                    ),
                ).getOrThrow()

            repo
                .saveLichVmSettings(
                    LichVmSettings(
                        baseUrl = "https://lich.example.com",
                        controlToken = "secret-control-token",
                        uploadScripts = false,
                        scriptsDirectoryOverride = "/local/lich/scripts",
                    ),
                ).getOrThrow()

            val settings = repository(store()).getLichVmSettings()
            assertFalse(settings.uploadScripts)
            assertEquals("/local/lich/scripts", settings.scriptsDirectoryOverride)
        }

    @Test
    fun logsDirectorySurvivesStoreReopenAndURLChanges() =
        runBlocking {
            val repo = repository(store())
            repo
                .saveLichVmSettings(
                    LichVmSettings(
                        baseUrl = "https://lich.example.com",
                        controlToken = "secret-control-token",
                        lichLogsDir = "/local/lich/logs",
                    ),
                ).getOrThrow()

            val reopened = repository(store())
            assertEquals("/local/lich/logs", reopened.getLichVmSettings().lichLogsDir)
            val raw =
                SystemFileSystem.source(Path(dir, "client.toml")).buffered().use {
                    it.readByteArray().decodeToString()
                }
            assertTrue(raw.contains("/local/lich/logs"))

            val cleared =
                repo
                    .saveLichVmSettings(
                        LichVmSettings(
                            baseUrl = "",
                            controlToken = "secret-control-token",
                            lichLogsDir = "/local/lich/logs",
                        ),
                    ).getOrThrow()
            assertEquals("/local/lich/logs", cleared.lichLogsDir)
            assertEquals("/local/lich/logs", repository(store()).getLichVmSettings().lichLogsDir)
        }

    @Test
    fun clientConfigStringRedactsTokensAndDeploymentUrl() {
        val config =
            ClientConfig(
                lichVmBaseUrl = "https://private.example.com",
                lichVmControlToken = "sensitive-control-token",
                lichVmScriptsDirectory = "/private/scripts",
                lichVmDatabasePath = "/private/lich.db3",
                lichVmLogsDirectory = "/private/lich/logs",
                mudMobileToken = "wlk_sensitive-token",
            )
        val text = config.toString()
        assertFalse(text.contains("https://private.example.com"))
        assertFalse(text.contains("sensitive-control-token"))
        assertFalse(text.contains("/private/scripts"))
        assertFalse(text.contains("/private/lich.db3"))
        assertFalse(text.contains("/private/lich/logs"))
        assertFalse(text.contains("wlk_sensitive-token"))
    }
}

private object UnusedClientSettingDaoForLichVm : ClientSettingDao {
    override suspend fun getAll(): List<ClientSettingEntity> = emptyList()

    override suspend fun getByKey(key: String): String? = null

    override fun observeByKey(key: String): Flow<String?> = flowOf(null)

    override suspend fun removeByKey(key: String) = Unit

    override suspend fun save(entity: ClientSettingEntity) = Unit
}
