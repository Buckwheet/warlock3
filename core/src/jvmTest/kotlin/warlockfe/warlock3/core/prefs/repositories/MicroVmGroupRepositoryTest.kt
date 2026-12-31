package warlockfe.warlock3.core.prefs.repositories

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import kotlinx.io.files.Path
import kotlinx.io.files.SystemFileSystem
import warlockfe.warlock3.core.prefs.config.ClientConfigStore
import warlockfe.warlock3.core.prefs.dao.AccountDao
import warlockfe.warlock3.core.prefs.models.AccountEntity
import warlockfe.warlock3.core.sge.MicroVmGroup
import java.nio.file.Files
import kotlin.io.path.deleteRecursively
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class MicroVmGroupRepositoryTest {
    private val fs = SystemFileSystem
    private lateinit var dir: Path

    @BeforeTest
    fun setUp() {
        dir = Path(Files.createTempDirectory("microvm-group-repo-test").toAbsolutePath().toString())
    }

    @OptIn(kotlin.io.path.ExperimentalPathApi::class)
    @AfterTest
    fun tearDown() {
        java.nio.file.Path
            .of(dir.toString())
            .deleteRecursively()
    }

    private suspend fun store() = ClientConfigStore(dir.toString(), fs).also { it.load() }

    private suspend fun seedConnections(store: ClientConfigStore) =
        ConnectionRepository(store, NoAccountsForGroups).apply {
            save("acct", "Tholan", "GS4", "Tholan")
            save("acct", "Aelith", "GS4", "Aelith")
            save("acct", "Bryn", "GS4", "Bryn")
        }

    @Test
    fun savedGroupRoundTripsThroughConnectionsToml() =
        runBlocking {
            val store = store()
            seedConnections(store)
            val repo = ConnectionRepository(store, NoAccountsForGroups)
            val id = repo.saveMicroVmGroup(null, "  Hunt team  ", listOf("gs4:tholan", "gs4:aelith"))
            assertNotNull(id)

            val reopened = ConnectionRepository(store(), NoAccountsForGroups)
            assertEquals(
                listOf(MicroVmGroup(id = id, name = "Hunt team", connectionIds = listOf("gs4:tholan", "gs4:aelith"))),
                reopened.observeMicroVmGroups().first(),
            )
        }

    @Test
    fun savingWithAnExistingIdUpdatesInPlace() =
        runBlocking {
            val store = store()
            seedConnections(store)
            val repo = ConnectionRepository(store, NoAccountsForGroups)
            val id = repo.saveMicroVmGroup(null, "One", listOf("gs4:tholan"))!!
            repo.saveMicroVmGroup(id, "Two", listOf("gs4:aelith", "gs4:bryn"))

            val groups = repo.observeMicroVmGroups().first()
            assertEquals(listOf(MicroVmGroup(id = id, name = "Two", connectionIds = listOf("gs4:aelith", "gs4:bryn"))), groups)
        }

    @Test
    fun blankNameOrNoKnownMembersIsNotSaved() =
        runBlocking {
            val store = store()
            seedConnections(store)
            val repo = ConnectionRepository(store, NoAccountsForGroups)

            assertNull(repo.saveMicroVmGroup(null, "   ", listOf("gs4:tholan")))
            assertNull(repo.saveMicroVmGroup(null, "Ghosts", listOf("gs4:nobody")))
            assertNull(repo.saveMicroVmGroup(null, "Empty", emptyList()))
            assertTrue(repo.observeMicroVmGroups().first().isEmpty())
        }

    @Test
    fun unknownAndDuplicateMembersAreDroppedKeepingOrder() =
        runBlocking {
            val store = store()
            seedConnections(store)
            val repo = ConnectionRepository(store, NoAccountsForGroups)
            repo.saveMicroVmGroup(null, "Team", listOf("gs4:bryn", "gs4:nobody", "gs4:tholan", "gs4:bryn"))

            val group = repo.observeMicroVmGroups().first().single()
            assertEquals(listOf("gs4:bryn", "gs4:tholan"), group.connectionIds)
        }

    @Test
    fun deletingAConnectionRemovesItFromGroupsAndDropsEmptyGroups() =
        runBlocking {
            val store = store()
            seedConnections(store)
            val repo = ConnectionRepository(store, NoAccountsForGroups)
            repo.saveMicroVmGroup(null, "Duo", listOf("gs4:tholan", "gs4:aelith"))
            repo.saveMicroVmGroup(null, "Solo", listOf("gs4:tholan"))

            repo.deleteConnection("gs4:tholan")

            val groups = repo.observeMicroVmGroups().first()
            assertEquals(listOf("Duo"), groups.map { it.name })
            assertEquals(listOf("gs4:aelith"), groups.single().connectionIds)
        }

    @Test
    fun deletingAGroupRemovesIt() =
        runBlocking {
            val store = store()
            seedConnections(store)
            val repo = ConnectionRepository(store, NoAccountsForGroups)
            val id = repo.saveMicroVmGroup(null, "Team", listOf("gs4:tholan"))!!

            repo.deleteMicroVmGroup(id)

            assertTrue(repo.observeMicroVmGroups().first().isEmpty())
        }
}

private object NoAccountsForGroups : AccountDao {
    override suspend fun getAll(): List<AccountEntity> = emptyList()

    override fun observeAll(): Flow<List<AccountEntity>> = flowOf(emptyList())

    override suspend fun getByUsername(username: String): AccountEntity? = null

    override suspend fun save(account: AccountEntity) = Unit

    override suspend fun insertIfAbsent(account: AccountEntity) = Unit

    override suspend fun delete(username: String) = Unit
}
