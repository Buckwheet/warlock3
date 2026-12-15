package warlockfe.warlock3.core.prefs.repositories

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.io.files.SystemFileSystem
import warlockfe.warlock3.core.prefs.config.CharacterConfigStore
import warlockfe.warlock3.core.prefs.config.GLOBAL_CHARACTER_ID
import warlockfe.warlock3.core.prefs.models.AliasEntity
import warlockfe.warlock3.core.text.Alias
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.uuid.Uuid

class AliasRepositoryInvalidRegexTest {
    private val charA = "gs4:tholan"
    private val charB = "gs4:other"
    private val invalidPattern = "([unclosed"

    private fun withRepo(block: suspend CoroutineScope.(CharacterConfigStore, AliasRepository) -> Unit) =
        runBlocking {
            val dir = Files.createTempDirectory("alias-test").toAbsolutePath()
            try {
                val store = CharacterConfigStore(dir.toString(), SystemFileSystem).apply { load() }
                coroutineScope { block(store, AliasRepository(store)) }
            } finally {
                dir.toFile().deleteRecursively()
            }
        }

    private suspend fun AliasRepository.add(
        owner: String,
        pattern: String,
        rep: String = "nope",
    ): Uuid = Uuid.random().also { save(AliasEntity(it, owner, pattern, rep)) }

    private suspend fun Channel<List<Alias>>.next(): List<Alias> = withTimeout(2_000) { receive() }

    private fun CoroutineScope.collectAliases(
        repo: AliasRepository,
        id: String,
    ) = Channel<List<Alias>>(Channel.UNLIMITED).let { ch -> launch { repo.observeForCharacter(id).collect(ch::send) } to ch }

    private suspend fun CoroutineScope.withTwoCollectors(
        repo: AliasRepository,
        checkLookOnB: Boolean = false,
        block: suspend (aJob: Job, aUpdates: Channel<List<Alias>>, bUpdates: Channel<List<Alias>>) -> Unit,
    ) {
        val (aJob, aUpdates) = collectAliases(repo, charA)
        val (bJob, bUpdates) = collectAliases(repo, charB)
        try {
            aUpdates.next()
            bUpdates.next().also { if (checkLookOnB) assertLookAlias(it) }
            assertEquals(listOf(invalidPattern), repo.invalidAliases.value)
            block(aJob, aUpdates, bUpdates)
        } finally {
            aJob.cancelAndJoin()
            bJob.cancelAndJoin()
        }
    }

    private fun assertLookAlias(aliases: List<Alias>) = assertEquals("examine", aliases.single().replace("look"))

    @Test
    fun invalidAlias_isReportedWhileValidAliasesLoad_andRemovalClearsReport() =
        withRepo { _, repo ->
            repo.add(charA, "^(look)$", "examine")
            val invalidId = repo.add(charA, invalidPattern)
            assertLookAlias(repo.observeForCharacter(charA).first())
            assertEquals(listOf(invalidPattern), repo.invalidAliases.value)

            repo.deleteById(invalidId)
            assertLookAlias(repo.observeForCharacter(charA).first())
            assertEquals(emptyList(), repo.invalidAliases.value)
        }

    @Test
    fun validCharacterEmission_preservesAnotherCharactersInvalidReport() =
        withRepo { _, repo ->
            val invalidId = repo.add(charA, invalidPattern)
            repo.add(charB, "^(look)$", "examine")
            withTwoCollectors(repo, checkLookOnB = true) { _, aUpdates, bUpdates ->
                repo.add(charB, "^(wave)$", "say hi")
                assertEquals(2, bUpdates.next().size)
                assertEquals(listOf(invalidPattern), repo.invalidAliases.value)

                repo.deleteById(invalidId)
                aUpdates.next()
                assertEquals(emptyList(), repo.invalidAliases.value)
            }
        }

    @Test
    fun removedGlobalInvalidAlias_clearsReport_afterAnotherCollectorStops() =
        withRepo { _, repo ->
            val globalInvalidId = repo.add(GLOBAL_CHARACTER_ID, invalidPattern)
            withTwoCollectors(repo) { aJob, _, bUpdates ->
                aJob.cancelAndJoin()
                assertEquals(listOf(invalidPattern), repo.invalidAliases.value)

                repo.deleteById(globalInvalidId)
                bUpdates.next()
                assertEquals(emptyList(), repo.invalidAliases.value)
            }
        }

    @Test
    fun removedCharacterInvalidAlias_clearsReport_afterCollectorStops_whileAnotherRemainsObserved() =
        withRepo { _, repo ->
            val invalidId = repo.add(charA, invalidPattern)
            repo.add(charB, "^(look)$", "examine")
            withTwoCollectors(repo, checkLookOnB = true) { aJob, _, _ ->
                aJob.cancelAndJoin()
                assertEquals(listOf(invalidPattern), repo.invalidAliases.value)

                repo.deleteById(invalidId)
                withTimeout(2_000) { repo.invalidAliases.first { it.isEmpty() } }
                assertEquals(emptyList(), repo.invalidAliases.value)
            }
        }

    @Test
    fun removedInvalidAliasThroughStore_clearsReport_afterAllCollectorsStop() =
        withRepo { store, repo ->
            repo.add(charA, invalidPattern)
            val (job, updates) = collectAliases(repo, charA)
            updates.next()
            assertEquals(listOf(invalidPattern), repo.invalidAliases.value)
            job.cancelAndJoin()
            assertEquals(listOf(invalidPattern), repo.invalidAliases.value)
            store.mutate(charA) { it.copy(aliases = emptyList()) }
            assertEquals(emptyList(), repo.invalidAliases.value)
            assertEquals(emptyList(), repo.invalidAliases.first())
        }
}
