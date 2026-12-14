package warlockfe.warlock3.core.prefs.repositories

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.io.files.Path
import kotlinx.io.files.SystemFileSystem
import warlockfe.warlock3.core.prefs.config.CharacterConfigStore
import warlockfe.warlock3.core.prefs.config.GLOBAL_CHARACTER_ID
import warlockfe.warlock3.core.prefs.models.AliasEntity
import java.nio.file.Files
import kotlin.io.path.deleteRecursively
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.uuid.Uuid

class AliasRepositoryInvalidRegexTest {
    private val fs = SystemFileSystem
    private lateinit var dir: Path
    private lateinit var configDir: String

    @BeforeTest
    fun setUp() {
        dir = Path(Files.createTempDirectory("alias-test").toAbsolutePath().toString())
        configDir = dir.toString()
    }

    @OptIn(kotlin.io.path.ExperimentalPathApi::class)
    @AfterTest
    fun tearDown() {
        java.nio.file.Path
            .of(dir.toString())
            .deleteRecursively()
    }

    @Test
    fun invalidAlias_isReportedWhileValidAliasesLoad_andRemovalClearsReport() =
        runBlocking {
            val store = CharacterConfigStore(configDir, fs)
            store.load()
            val repo = AliasRepository(store)
            val char = "gs4:tholan"
            val valid = AliasEntity(Uuid.random(), char, "^(look)$", "examine")
            val invalidPattern = "([unclosed"
            val invalid = AliasEntity(Uuid.random(), char, invalidPattern, "nope")
            repo.save(valid)
            repo.save(invalid)

            val aliases = repo.observeForCharacter(char).first()
            assertEquals(1, aliases.size)
            assertTrue(aliases.single().replace("look") == "examine")
            assertEquals(listOf(invalidPattern), repo.invalidAliases.value)

            repo.deleteById(invalid.id)

            val afterRemoval = repo.observeForCharacter(char).first()
            assertEquals(1, afterRemoval.size)
            assertTrue(afterRemoval.single().replace("look") == "examine")
            assertEquals(emptyList(), repo.invalidAliases.value)
        }

    @Test
    fun validCharacterEmission_preservesAnotherCharactersInvalidReport() =
        runBlocking {
            val store = CharacterConfigStore(configDir, fs)
            store.load()
            val repo = AliasRepository(store)
            val charA = "gs4:tholan"
            val charB = "gs4:other"
            val invalidPattern = "([unclosed"
            val invalid = AliasEntity(Uuid.random(), charA, invalidPattern, "nope")
            val validB = AliasEntity(Uuid.random(), charB, "^(look)$", "examine")
            repo.save(invalid)
            repo.save(validB)

            coroutineScope {
                val aLoaded = CompletableDeferred<Unit>()
                val aCleared = CompletableDeferred<Unit>()
                val bLoaded = CompletableDeferred<Unit>()
                val bUpdated = CompletableDeferred<Unit>()
                var aEmissions = 0
                val aJob =
                    launch {
                        repo.observeForCharacter(charA).collect {
                            aEmissions++
                            if (aEmissions == 1) aLoaded.complete(Unit)
                            if (aEmissions == 2) aCleared.complete(Unit)
                        }
                    }
                val bJob =
                    launch {
                        repo.observeForCharacter(charB).collect { aliases ->
                            bLoaded.complete(Unit)
                            if (aliases.size == 2) bUpdated.complete(Unit)
                        }
                    }
                aLoaded.await()
                bLoaded.await()
                assertEquals(listOf(invalidPattern), repo.invalidAliases.value)

                val validB2 = AliasEntity(Uuid.random(), charB, "^(wave)$", "say hi")
                repo.save(validB2)
                bUpdated.await()
                assertEquals(listOf(invalidPattern), repo.invalidAliases.value)

                repo.deleteById(invalid.id)
                aCleared.await()
                assertEquals(emptyList(), repo.invalidAliases.value)

                aJob.cancel()
                bJob.cancel()
            }
        }

    @Test
    fun removedGlobalInvalidAlias_clearsReport_afterAnotherCollectorStops() =
        runBlocking {
            val store = CharacterConfigStore(configDir, fs)
            store.load()
            val repo = AliasRepository(store)
            val charA = "gs4:tholan"
            val charB = "gs4:other"
            val invalidPattern = "([unclosed"
            val globalInvalid = AliasEntity(Uuid.random(), GLOBAL_CHARACTER_ID, invalidPattern, "nope")
            repo.save(globalInvalid)

            coroutineScope {
                val aLoaded = CompletableDeferred<Unit>()
                val bLoaded = CompletableDeferred<Unit>()
                val bCleared = CompletableDeferred<Unit>()
                var bEmissions = 0
                val aJob =
                    launch {
                        repo.observeForCharacter(charA).collect {
                            aLoaded.complete(Unit)
                        }
                    }
                val bJob =
                    launch {
                        repo.observeForCharacter(charB).collect {
                            bEmissions++
                            if (bEmissions == 1) bLoaded.complete(Unit)
                            if (bEmissions == 2) bCleared.complete(Unit)
                        }
                    }
                aLoaded.await()
                bLoaded.await()
                assertEquals(listOf(invalidPattern), repo.invalidAliases.value)

                aJob.cancelAndJoin()
                assertEquals(listOf(invalidPattern), repo.invalidAliases.value)

                repo.deleteById(globalInvalid.id)
                bCleared.await()
                assertEquals(emptyList(), repo.invalidAliases.value)

                bJob.cancelAndJoin()
            }
        }
}
