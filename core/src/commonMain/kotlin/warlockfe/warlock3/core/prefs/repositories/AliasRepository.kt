package warlockfe.warlock3.core.prefs.repositories

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import warlockfe.warlock3.core.prefs.config.AliasConfig
import warlockfe.warlock3.core.prefs.config.CharacterConfigStore
import warlockfe.warlock3.core.prefs.config.GLOBAL_CHARACTER_ID
import warlockfe.warlock3.core.prefs.config.toConfig
import warlockfe.warlock3.core.prefs.config.toEntity
import warlockfe.warlock3.core.prefs.models.AliasEntity
import warlockfe.warlock3.core.text.Alias
import kotlin.uuid.Uuid

class AliasRepository(
    private val store: CharacterConfigStore,
) {
    private val _invalidAliases = MutableStateFlow<List<String>>(emptyList())

    /** Patterns of aliases that failed to compile as a regular expression during observation. */
    val invalidAliases: StateFlow<List<String>> = _invalidAliases.asStateFlow()
    private val invalidByOwner = mutableMapOf<String, List<String>>()
    private val invalidLock = Mutex()

    fun observeForCharacter(characterId: String): Flow<List<Alias>> {
        val owners =
            if (characterId == GLOBAL_CHARACTER_ID) listOf(GLOBAL_CHARACTER_ID) else listOf(characterId, GLOBAL_CHARACTER_ID)
        return store.configs
            .onEach { syncInvalidOwners(owners) }
            .map { allConfigs -> owners.map { owner -> allConfigs[owner]?.aliases.orEmpty() } }
            .distinctUntilChanged()
            .map { lists -> lists.flatten().mapNotNull(::tryCompileAlias) }
    }

    fun observeByCharacter(characterId: String): Flow<List<AliasEntity>> =
        store.observe(characterId).map { config -> config.aliases.map { it.toEntity(characterId) } }

    suspend fun save(alias: AliasEntity) {
        val config = alias.toConfig()
        store.mutate(alias.characterId) { current ->
            current.copy(aliases = current.aliases.upsert(config))
        }
        syncInvalidOwners()
    }

    suspend fun deleteById(id: Uuid) {
        val idString = id.toString()
        val owner =
            store.snapshot().entries.firstOrNull { (_, config) ->
                config.aliases.any { it.id == idString }
            } ?: return
        store.mutate(owner.key) { current ->
            current.copy(aliases = current.aliases.filterNot { it.id == idString })
        }
        syncInvalidOwners()
    }

    private suspend fun syncInvalidOwners(registerOwners: List<String> = emptyList()) {
        invalidLock.withLock {
            val snapshot = store.snapshot()
            for (owner in (invalidByOwner.keys + registerOwners)) {
                val invalid =
                    snapshot[owner]
                        ?.aliases
                        .orEmpty()
                        .filter { tryCompileAlias(it) == null }
                        .map { it.pattern }
                if (invalid.isEmpty()) {
                    invalidByOwner.remove(owner)
                } else {
                    invalidByOwner[owner] = invalid
                }
            }
            _invalidAliases.value = invalidByOwner.values.flatten()
        }
    }

    private fun tryCompileAlias(config: AliasConfig): Alias? =
        try {
            Alias(config.pattern, config.replacement)
        } catch (_: Exception) {
            null
        }
}

// Mirror the old table's uniqueness (id primary key): replace a matching alias in place (so an edit
// keeps its position) and drop any other entry colliding on id or pattern; a new one is appended.
private fun List<AliasConfig>.upsert(item: AliasConfig): List<AliasConfig> {
    val existingIndex = indexOfFirst { it.id == item.id || it.pattern == item.pattern }
    if (existingIndex < 0) return this + item
    return mapIndexedNotNull { index, existing ->
        when {
            index == existingIndex -> item
            existing.id == item.id || existing.pattern == item.pattern -> null
            else -> existing
        }
    }
}
