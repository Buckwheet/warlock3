package warlockfe.warlock3.core.prefs.config

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.runBlocking
import kotlinx.io.files.Path
import kotlinx.io.files.SystemFileSystem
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

class ShowNewTabUberBarSettingTest {
    private lateinit var dir: Path

    @BeforeTest
    fun setUp() {
        dir = Path(Files.createTempDirectory("show-new-tab-uber-bar-test").toAbsolutePath().toString())
    }

    @OptIn(kotlin.io.path.ExperimentalPathApi::class)
    @AfterTest
    fun tearDown() {
        java.nio.file.Path
            .of(dir.toString())
            .deleteRecursively()
    }

    private suspend fun store() = ClientConfigStore(dir.toString(), SystemFileSystem).also { it.load() }

    @Test
    fun aNewConfigHasTheSettingOff() =
        runBlocking {
            assertFalse(ClientConfig().showNewTabUberBar)
            assertFalse(store().currentClient().showNewTabUberBar)
        }

    @Test
    fun turningTheSettingOnIsKeptAcrossAReload() =
        runBlocking {
            repository().putShowNewTabUberBar(true)
            assertTrue(store().currentClient().showNewTabUberBar)
        }

    @Test
    fun turningTheSettingBackOffIsKeptAcrossAReload() =
        runBlocking {
            store().mutateClient { it.copy(showNewTabUberBar = true) }
            store().mutateClient { it.copy(showNewTabUberBar = false) }
            assertFalse(store().currentClient().showNewTabUberBar)
        }

    @Test
    fun theObservedFlowEmitsTheStoredValue() =
        runBlocking {
            val repository = repository()
            assertFalse(repository.observeShowNewTabUberBar().first())
            repository.putShowNewTabUberBar(true)
            assertTrue(repository.observeShowNewTabUberBar().first())
        }

    @Test
    fun repositoryPutAndReadWork() =
        runBlocking {
            val repository = repository()
            repository.putShowNewTabUberBar(true)
            assertTrue(repository.currentShowNewTabUberBar())
            assertTrue(repository.observeShowNewTabUberBar().first())
        }

    private suspend fun repository() =
        ClientSettingRepository(
            clientSettingDao = NoopClientSettingDao,
            clientConfigStore = store(),
            warlockDirs =
                WarlockDirs(
                    homeDir = dir.toString(),
                    dataDir = dir.toString(),
                    configDir = dir.toString(),
                    logDir = dir.toString(),
                ),
            settingsProblems = SettingsProblems(dir.toString()),
        )
}

private object NoopClientSettingDao : ClientSettingDao {
    override suspend fun getAll(): List<ClientSettingEntity> = emptyList()

    override suspend fun getByKey(key: String): String? = null

    override fun observeByKey(key: String): Flow<String?> = kotlinx.coroutines.flow.flowOf(null)

    override suspend fun removeByKey(key: String) = Unit

    override suspend fun save(entity: ClientSettingEntity) = Unit
}
