package warlockfe.warlock3.core.prefs.repositories

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.Flow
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
            val dir = Files.createTempDirectory("alias-test").toFile()
            try {
                val store = CharacterConfigStore(dir.absolutePath, SystemFileSystem).apply { load() }
                coroutineScope { block(store, AliasRepository(store)) }
            } finally {
                dir.deleteRecursively()
            }
        }

    private suspend fun AliasRepository.add(
        owner: String,
        pattern: String,
        rep: String = "nope",
    ) = Uuid.random().also { save(AliasEntity(it, owner, pattern, rep)) }

    private suspend fun <T> Channel<T>.next(): T = withTimeout(2_000) { receive() }

    private suspend fun <T> CoroutineScope.withCollector(
        flow: Flow<T>,
        block: suspend (Job, Channel<T>) -> Unit,
    ) {
        val ch = Channel<T>(Channel.UNLIMITED)
        val job = launch { flow.collect(ch::send) }
        try {
            block(job, ch)
        } finally {
            job.cancelAndJoin()
        }
    }

    private suspend fun CoroutineScope.withTwoCollectors(
        repo: AliasRepository,
        checkLookOnB: Boolean = false,
        block: suspend (Job, Channel<List<Alias>>, Channel<List<Alias>>, Channel<List<String>>) -> Unit,
    ) = withCollector(repo.observeForCharacter(charA)) { aJob, aUpdates ->
        withCollector(repo.observeForCharacter(charB)) { _, bUpdates ->
            withCollector(repo.invalidAliases) { _, diagnostics ->
                aUpdates.next()
                bUpdates.next().also { if (checkLookOnB) assertLookAlias(it) }
                assertEquals(listOf(invalidPattern), diagnostics.next())
                block(aJob, aUpdates, bUpdates, diagnostics)
            }
        }
    }

    private fun assertLookAlias(aliases: List<Alias>) = assertEquals("examine", aliases.single().replace("look"))

    @Test
    fun invalidAlias_isReportedWhileValidAliasesLoad_andRemovalClearsReport() =
        withRepo { _, repo ->
            withCollector(repo.invalidAliases) { _, diagnostics ->
                assertEquals(emptyList(), diagnostics.next())
                repo.add(charA, "^(look)$", "examine")
                val invalidId = repo.add(charA, invalidPattern)
                assertEquals(listOf(invalidPattern), diagnostics.next())
                assertLookAlias(repo.observeForCharacter(charA).first())
                repo.deleteById(invalidId)
                assertEquals(emptyList(), diagnostics.next())
                assertLookAlias(repo.observeForCharacter(charA).first())
            }
        }

    @Test
    fun validCharacterEmission_preservesAnotherCharactersInvalidReport() =
        withRepo { _, repo ->
            val invalidId = repo.add(charA, invalidPattern)
            repo.add(charB, "^(look)$", "examine")
            withTwoCollectors(repo, checkLookOnB = true) { _, aUpdates, bUpdates, diagnostics ->
                repo.add(charB, "^(wave)$", "say hi")
                assertEquals(2, bUpdates.next().size)
                assertEquals(listOf(invalidPattern), repo.invalidAliases.value)
                repo.deleteById(invalidId)
                aUpdates.next()
                assertEquals(emptyList(), diagnostics.next())
            }
        }

    @Test
    fun removedGlobalInvalidAlias_clearsReport_afterAnotherCollectorStops() =
        withRepo { _, repo ->
            val globalInvalidId = repo.add(GLOBAL_CHARACTER_ID, invalidPattern)
            withTwoCollectors(repo) { aJob, _, bUpdates, diagnostics ->
                aJob.cancelAndJoin()
                repo.deleteById(globalInvalidId)
                bUpdates.next()
                assertEquals(emptyList(), diagnostics.next())
            }
        }

    @Test
    fun removedCharacterInvalidAlias_clearsReport_afterCollectorStops_whileAnotherRemainsObserved() =
        withRepo { _, repo ->
            val invalidId = repo.add(charA, invalidPattern)
            repo.add(charB, "^(look)$", "examine")
            withTwoCollectors(repo, checkLookOnB = true) { aJob, _, _, diagnostics ->
                aJob.cancelAndJoin()
                repo.deleteById(invalidId)
                assertEquals(emptyList(), diagnostics.next())
            }
        }

    @Test
    fun removedInvalidAliasThroughStore_clearsReport_afterAllCollectorsStop() =
        withRepo { store, repo ->
            repo.add(charA, invalidPattern)
            withCollector(repo.observeForCharacter(charA)) { job, updates ->
                updates.next()
                job.cancelAndJoin()
                assertEquals(listOf(invalidPattern), repo.invalidAliases.value)
                store.mutate(charA) { it.copy(aliases = emptyList()) }
                assertEquals(emptyList(), repo.invalidAliases.value)
            }
        }
}
